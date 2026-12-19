package com.bluedragonmc.steelworldgen;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages the external world generation provider process and the socket protocol
 * used to request chunks from it.
 *
 * <p>The provider executable is read from {@code /native/worldgen-provider}. Exactly one
 * provider native artifact (either {@code steelworldgen-native-steel} or
 * {@code steelworldgen-native-calcite}) should be on the classpath.
 *
 * <p>By default the executable is started on a temporary Unix domain socket. An
 * already-running server can instead be supplied by passing its endpoint (a Unix
 * socket path or an {@code IP:port} pair) to the constructor.
 *
 * <p>See {@code PROTOCOL.md} in the repository root for a detailed description of the network protocol.
 */
public final class ProviderServer implements AutoCloseable {
    /** JAR resource holding the provider executable. */
    public static final String BINARY_RESOURCE = "/native/worldgen-provider";
    /** How the provider is named in messages and thread names. */
    private static final String PROCESS_NAME = "worldgen-provider";

    /** Bytes in a request: seed(8) + chunk_x(4) + chunk_z(4) + dimension(1). */
    private static final int REQUEST_BYTES = 17;

    private static final long STARTUP_TIMEOUT_MS = 30_000;
    private static final long PROCESS_STOP_TIMEOUT_MS = 5_000;
    /** Maximum time to wait for a single chunk response. */
    private static final long REQUEST_TIMEOUT_MS = 60_000;
    /** Maximum time to wait for a TCP connection to be established. */
    private static final long CONNECT_TIMEOUT_MS = 10_000;
    /** Upper bound on a response payload; protects against corrupt length prefixes. */
    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    /** How long to wait for an exiting process after a connection failure. */
    private static final long PROCESS_EXIT_GRACE_MS = 500;
    /** Minimum time between restarts of a crashed process, to avoid crash-looping. */
    private static final long RESTART_COOLDOWN_MS = 10_000;
    /** How long an owned provider process may be unused before being stopped. */
    private static final long IDLE_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(5);
    /** How often the idle watcher checks the last request time. */
    private static final long IDLE_CHECK_INTERVAL_MS = 1_000;

    /** Closes a channel when a request exceeds its timeout. */
    private static final ScheduledExecutorService TIMEOUT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, PROCESS_NAME + "-timeout");
                thread.setDaemon(true);
                return thread;
            });

    /** True when this instance spawned the provider process and may restart it. */
    private final boolean ownsProcess;
    /** Extracted provider executable, or null when connecting to an external server. */
    private final Path executable;
    /** Whether {@link #executable} was extracted and should be deleted on close. */
    private final boolean deleteExecutableOnClose;
    /** Where this client connects (a Unix domain socket or TCP address). */
    private final SocketAddress connectAddress;
    /** Unix socket file the owned process listens on, or null for external servers. */
    private final Path socketPath;

    private final ConnectionPool connections;

    private final long idleTimeoutMs;
    private final Thread idleWatcher;
    private final Thread shutdownHook;

    private final Object restartLock = new Object();
    private volatile Process process;
    private volatile long lastRestartNanos;
    private volatile boolean closed;
    /** Number of requests currently in progress; guarded by {@link #restartLock}. */
    private int activeRequests;
    /** Timestamp of the latest request start or finish; guarded by {@link #restartLock}. */
    private long lastActivityNanos;

    /**
     * Extracts the embedded provider executable and starts it on a fresh Unix socket in
     * the system temporary directory.
     *
     * @throws IOException if the executable cannot be extracted, started, or reached.
     */
    public ProviderServer() throws IOException {
        this(null, null, IDLE_TIMEOUT_MS);
    }

    /**
     * When {@code endpoint} is null or blank, behaves like the no-argument constructor:
     * the embedded executable is extracted and started on a fresh Unix socket. Otherwise
     * the endpoint refers to an already-running provider server (a Unix socket path or an
     * {@code IP:port} pair such as {@code 0.0.0.0:4096}) that this instance connects to
     * without starting a process; the caller owns that server's lifecycle.
     *
     * @param endpoint Unix socket path or {@code IP:port} pair of an existing server, or
     *                 null/blank to start an embedded server.
     * @throws IOException if the executable cannot be extracted, started, or reached.
     */
    public ProviderServer(String endpoint) throws IOException {
        this(endpoint, null, IDLE_TIMEOUT_MS);
    }

    /**
     * Starts the provider executable at {@code executable} on a fresh Unix socket instead
     * of extracting one from the classpath. Used by tests and tools that manage binaries
     * outside the JAR.
     *
     * @param executable path to the provider executable
     * @throws IOException if the executable cannot be started or reached.
     */
    public ProviderServer(Path executable) throws IOException {
        this(null, executable, IDLE_TIMEOUT_MS);
    }

    /** Starts the given executable with a custom idle timeout. Package-private for tests. */
    ProviderServer(Path executable, long idleTimeoutMs) throws IOException {
        this(null, executable, idleTimeoutMs);
    }

    private ProviderServer(String endpoint, Path executable, long idleTimeoutMs) throws IOException {
        if (idleTimeoutMs <= 0) {
            throw new IllegalArgumentException("idleTimeoutMs must be positive");
        }
        this.idleTimeoutMs = idleTimeoutMs;
        boolean owns = endpoint == null || endpoint.isBlank();
        this.ownsProcess = owns;
        Path ownedSocket = null;
        Path ownedExecutable = null;
        boolean deleteExecutable = false;
        Thread watcher = null;
        boolean ready = false;
        try {
            if (owns) {
                ownedSocket = Files.createTempFile(PROCESS_NAME, ".sock");
                this.socketPath = ownedSocket;
                this.connectAddress = UnixDomainSocketAddress.of(ownedSocket);
                if (executable != null) {
                    if (!Files.isRegularFile(executable)) {
                        throw new IOException("Provider executable not found: " + executable);
                    }
                    this.executable = executable;
                } else {
                    ownedExecutable = extractExecutable();
                    this.executable = ownedExecutable;
                    deleteExecutable = true;
                }
                this.deleteExecutableOnClose = deleteExecutable;
                this.process = spawn();
            } else {
                this.socketPath = null;
                this.connectAddress = resolveEndpoint(endpoint);
                this.executable = null;
                this.deleteExecutableOnClose = false;
                this.process = null;
            }
            waitForSocket();

            int poolSize = Math.max(2, Math.min(Runtime.getRuntime().availableProcessors() * 3, 64));
            this.connections = new ConnectionPool(poolSize, this::connect);

            if (owns) {
                this.lastActivityNanos = System.nanoTime();
                watcher = new Thread(this::watchIdle, PROCESS_NAME + "-idle");
                watcher.setDaemon(true);
                this.idleWatcher = watcher;
                watcher.start();
                this.shutdownHook = new Thread(this::close, PROCESS_NAME + "-shutdown");
                Runtime.getRuntime().addShutdownHook(this.shutdownHook);
            } else {
                this.idleWatcher = null;
                this.shutdownHook = null;
            }
            ready = true;
        } finally {
            if (!ready) {
                if (watcher != null) {
                    watcher.interrupt();
                }
                if (owns) {
                    Process current = process;
                    if (current != null) {
                        stopProcess(current);
                        process = null;
                    }
                    if (ownedSocket != null) {
                        deletePath(ownedSocket);
                    }
                    if (deleteExecutable && ownedExecutable != null) {
                        deletePath(ownedExecutable);
                    }
                }
            }
        }
    }

    /**
     * Requests the serialized chunk sections for the given overworld chunk, blocking until
     * done. Shorthand for {@code requestChunk(seed, Dimension.OVERWORLD, chunkX, chunkZ)}.
     *
     * @param seed    world seed
     * @param chunkX  chunk X coordinate
     * @param chunkZ  chunk Z coordinate
     * @return the chunk's sections in Minecraft's network serialization format
     * @throws IOException if the request could not be sent or the process failed
     */
    public byte[] requestChunk(long seed, int chunkX, int chunkZ) throws IOException {
        return requestChunk(seed, Dimension.OVERWORLD, chunkX, chunkZ);
    }

    /**
     * Requests the serialized chunk sections for the given chunk in the given dimension,
     * blocking until done.
     *
     * @param seed      world seed
     * @param dimension dimension to generate
     * @param chunkX    chunk X coordinate
     * @param chunkZ    chunk Z coordinate
     * @return the chunk's sections in Minecraft's network serialization format
     * @throws IOException if the request could not be sent or the process failed
     */
    public byte[] requestChunk(long seed, Dimension dimension, int chunkX, int chunkZ) throws IOException {
        beginRequest();
        try {
            // Retry once on a fresh connection for a stale pooled channel, and once more if
            // an owned process stopped or exited after being idle.
            for (int attempt = 0; attempt < 3; attempt++) {
                SocketChannel channel = null;
                Process requestProcess = process;
                try {
                    channel = connections.borrow();
                    byte[] data = requestChunk(channel, seed, dimension, chunkX, chunkZ);
                    connections.release(channel);
                    return data;
                } catch (IOException | RuntimeException e) {
                    if (channel != null) {
                        connections.discard(channel);
                    }
                    if (e instanceof ProviderErrorException || e instanceof ProviderTimeoutException) {
                        throw e;
                    }
                    if (attempt == 2) {
                        throw e;
                    }
                    boolean retry;
                    if (ownsProcess) {
                        if (requestProcess == null) {
                            throw e;
                        }
                        if (!requestProcess.isAlive()) {
                            retry = restartIfStoppedOrExiting(requestProcess);
                        } else if (attempt == 0) {
                            retry = true;
                        } else {
                            retry = restartIfStoppedOrExiting(requestProcess);
                        }
                    } else {
                        retry = attempt == 0;
                    }
                    if (!retry) {
                        throw e;
                    }
                }
            }
            throw new AssertionError("unreachable");
        } finally {
            endRequest();
        }
    }

    private void beginRequest() throws IOException {
        synchronized (restartLock) {
            if (closed) {
                throw new IOException(PROCESS_NAME + " server is closed");
            }
            activeRequests++;
            lastActivityNanos = System.nanoTime();
        }
    }

    private void endRequest() {
        synchronized (restartLock) {
            activeRequests--;
            lastActivityNanos = System.nanoTime();
        }
    }

    /** Stops an owned process once no requests have used it for the idle timeout. */
    private void watchIdle() {
        long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(idleTimeoutMs);
        while (true) {
            try {
                Thread.sleep(IDLE_CHECK_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            synchronized (restartLock) {
                if (closed) {
                    return;
                }
                Process current = process;
                if (current == null || activeRequests > 0) {
                    continue;
                }
                if (current.isAlive() && System.nanoTime() - lastActivityNanos < timeoutNanos) {
                    continue;
                }
                connections.closeAll();
                if (current.isAlive()) {
                    stopProcess(current);
                }
                deleteSocket();
            }
        }
    }

    @Override
    public void close() {
        synchronized (restartLock) {
            if (closed) {
                return;
            }
            closed = true;
            if (idleWatcher != null) {
                idleWatcher.interrupt();
            }
            connections.closeAll();
            if (ownsProcess) {
                Process current = process;
                if (current != null) {
                    stopProcess(current);
                }
                deleteSocket();
                if (deleteExecutableOnClose && executable != null) {
                    deletePath(executable);
                }
            }
            if (shutdownHook != null) {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdownHook);
                } catch (IllegalStateException ignored) {
                    // The JVM is already shutting down; the hook is running or about to run.
                }
            }
        }
    }

    /**
     * The currently managed provider process, or null when connected to an external
     * server. Package-private for tests.
     */
    Process process() {
        return process;
    }

    private byte[] requestChunk(SocketChannel channel, long seed, Dimension dimension, int chunkX, int chunkZ) throws IOException {
        Object timeoutLock = new Object();
        boolean[] finished = {false};
        AtomicBoolean timedOut = new AtomicBoolean(false);
        ScheduledFuture<?> timeout = TIMEOUT_SCHEDULER.schedule(() -> {
            synchronized (timeoutLock) {
                if (!finished[0]) {
                    timedOut.set(true);
                    closeChannel(channel);
                }
            }
        }, REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        try {
            ByteBuffer request = ByteBuffer.allocate(REQUEST_BYTES);
            request.putLong(seed);
            request.putInt(chunkX);
            request.putInt(chunkZ);
            request.put(dimension.getId());
            request.flip();
            writeFully(channel, request);

            ByteBuffer length = ByteBuffer.allocate(4);
            readFully(channel, length);
            int payloadLength = length.flip().getInt();
            if (payloadLength < 4 || payloadLength > MAX_RESPONSE_BYTES) {
                throw new IOException(
                        "Invalid response payload length from " + PROCESS_NAME + ": " + payloadLength);
            }

            ByteBuffer payload = ByteBuffer.allocate(payloadLength);
            readFully(channel, payload);
            payload.flip();

            int status = payload.getInt();
            if (status != 0) {
                throw new ProviderErrorException(PROCESS_NAME + " failed: " + readUtf8(payload));
            }

            byte[] data = new byte[payload.remaining()];
            payload.get(data);
            if (timedOut.get()) {
                throw new ProviderTimeoutException(
                        "Timed out waiting for " + PROCESS_NAME + " response", null);
            }
            return data;
        } catch (IOException e) {
            if (timedOut.get()) {
                throw new ProviderTimeoutException(
                        "Timed out waiting for " + PROCESS_NAME + " response", e);
            }
            throw e;
        } finally {
            synchronized (timeoutLock) {
                finished[0] = true;
            }
            timeout.cancel(false);
        }
    }

    /**
     * Restarts a dead owned process. Rate-limited so a binary that crashes on startup
     * doesn't cause an unbounded restart loop. Any in-flight requests keep using their
     * own connections; this just resets the pool for new ones.
     */
    private void restartLocked() throws IOException {
        if (closed) {
            throw new IOException(PROCESS_NAME + " server is closed");
        }
        if (isAlive()) {
            return; // another thread already brought it back
        }
        long now = System.nanoTime();
        if (now - lastRestartNanos < TimeUnit.MILLISECONDS.toNanos(RESTART_COOLDOWN_MS)) {
            throw new IOException(PROCESS_NAME + " process died too recently to restart");
        }
        lastRestartNanos = now;
        connections.closeIdle();

        Process newProcess = spawn();
        this.process = newProcess;
        try {
            waitForSocket();
        } catch (IOException | RuntimeException e) {
            stopProcess(newProcess);
            throw e;
        }
        if (closed) {
            stopProcess(newProcess);
            throw new IOException(PROCESS_NAME + " server is closed");
        }
    }

    /**
     * After a failed request against an owned process, restarts the process if it
     * stopped (including exiting after being idle). Returns true if the caller should
     * retry the request against a live process.
     */
    private boolean restartIfStoppedOrExiting(Process failedProcess) throws IOException {
        synchronized (restartLock) {
            if (closed) {
                throw new IOException(PROCESS_NAME + " server is closed");
            }
            Process current = process;
            if (current == null) {
                return false;
            }
            if (current != failedProcess) {
                if (current.isAlive()) {
                    return true;
                }
                restartLocked();
                return true;
            }
            if (current.isAlive()) {
                // An idle provider may be exiting just as the connection drops; wait
                // briefly for it to finish before deciding it is still healthy.
                try {
                    if (!current.waitFor(PROCESS_EXIT_GRACE_MS, TimeUnit.MILLISECONDS)) {
                        return false;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            restartLocked();
            return true;
        }
    }

    private boolean isAlive() {
        Process current = process;
        return current != null && current.isAlive();
    }

    private Process spawn() throws IOException {
        ProcessBuilder builder = new ProcessBuilder(executable.toString(), socketPath.toString());
        builder.redirectErrorStream(true);
        Process newProcess = builder.start();
        drain(newProcess.getInputStream());
        return newProcess;
    }

    private SocketChannel connect() throws IOException {
        if (connectAddress instanceof UnixDomainSocketAddress) {
            SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
            try {
                channel.connect(connectAddress);
                return channel;
            } catch (IOException | RuntimeException e) {
                closeChannel(channel);
                throw e;
            }
        }

        SocketChannel channel = SocketChannel.open();
        try {
            channel.configureBlocking(false);
            boolean connected = channel.connect(connectAddress);
            if (!connected) {
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONNECT_TIMEOUT_MS);
                try (Selector selector = Selector.open()) {
                    channel.register(selector, SelectionKey.OP_CONNECT);
                    while (!channel.finishConnect()) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) {
                            throw new SocketTimeoutException(
                                    "Timed out connecting to " + PROCESS_NAME + " at " + connectAddress);
                        }
                        long waitMs = Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining));
                        if (selector.select(waitMs) == 0 && System.nanoTime() >= deadline) {
                            throw new SocketTimeoutException(
                                    "Timed out connecting to " + PROCESS_NAME + " at " + connectAddress);
                        }
                        selector.selectedKeys().clear();
                    }
                }
            }
            channel.configureBlocking(true);
            return channel;
        } catch (IOException | RuntimeException e) {
            closeChannel(channel);
            throw e;
        }
    }

    private void waitForSocket() throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STARTUP_TIMEOUT_MS);
        while (System.nanoTime() < deadline) {
            if (ownsProcess && !process.isAlive()) {
                throw new IOException(PROCESS_NAME + " process exited during startup");
            }
            try (SocketChannel probe = connect()) {
                return;
            } catch (IOException ignored) {
                // The listener is not accepting connections yet; retry.
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for " + PROCESS_NAME + " socket", e);
            }
        }
        throw new IOException("Timed out waiting for " + PROCESS_NAME + " at " + connectAddress);
    }

    /**
     * Returns whether the endpoint looks like a TCP {@code host:port} pair (the part after
     * the last {@code :} is a port number) rather than a Unix socket path.
     */
    private static boolean isTcpEndpoint(String endpoint) {
        int idx = endpoint.lastIndexOf(':');
        if (idx <= 0 || idx == endpoint.length() - 1) {
            return false;
        }
        for (int i = idx + 1; i < endpoint.length(); i++) {
            char c = endpoint.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /**
     * Converts a TCP endpoint the server listens on into the address this client connects
     * to. A wildcard bind address ({@code 0.0.0.0} / {@code ::}) is replaced by loopback,
     * since it cannot itself be connected to.
     */
    private static SocketAddress tcpConnectAddress(String endpoint) throws IOException {
        int idx = endpoint.lastIndexOf(':');
        if (idx <= 0 || idx == endpoint.length() - 1) {
            throw new IOException("Invalid TCP endpoint: " + endpoint);
        }
        String host = endpoint.substring(0, idx);
        String portString = endpoint.substring(idx + 1);
        int port;
        try {
            port = Integer.parseInt(portString);
        } catch (NumberFormatException e) {
            throw new IOException("Invalid TCP endpoint: " + endpoint, e);
        }
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            host = host.substring(1, host.length() - 1);
        }
        if (host.equals("0.0.0.0")) {
            host = "127.0.0.1";
        } else if (host.equals("::")) {
            host = "::1";
        }
        try {
            return new InetSocketAddress(host, port);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid TCP endpoint: " + endpoint, e);
        }
    }

    private static SocketAddress resolveEndpoint(String endpoint) throws IOException {
        if (isTcpEndpoint(endpoint)) {
            return tcpConnectAddress(endpoint);
        }
        return UnixDomainSocketAddress.of(Path.of(endpoint));
    }

    private static void ensureOneProvider() throws IOException {
        ClassLoader loader = ProviderServer.class.getClassLoader();
        boolean steel = loader.getResource("META-INF/steelworldgen/provider-steel") != null;
        boolean calcite = loader.getResource("META-INF/steelworldgen/provider-calcite") != null;
        if (steel && calcite) {
            throw new IOException(
                    "Both SteelMC and Calcite world generation providers are on the classpath; " +
                            "depend on exactly one of steelworldgen-native-steel or " +
                            "steelworldgen-native-calcite");
        }
    }

    private static Path extractExecutable() throws IOException {
        ensureOneProvider();
        try (InputStream in = ProviderServer.class.getResourceAsStream(BINARY_RESOURCE)) {
            if (in == null) {
                throw new IOException(
                        "World generation provider executable not found in JAR: " + BINARY_RESOURCE +
                                " (add steelworldgen-native-steel or steelworldgen-native-calcite)");
            }
            Path temp = Files.createTempFile(PROCESS_NAME, "");
            try {
                Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
                if (!temp.toFile().setExecutable(true)) {
                    throw new IOException("Failed to mark " + PROCESS_NAME + " executable: " + temp);
                }
                return temp;
            } catch (IOException | RuntimeException e) {
                deletePath(temp);
                throw e;
            }
        }
    }

    private void stopProcess(Process process) {
        process.destroy();
        try {
            if (!process.waitFor(PROCESS_STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private void deleteSocket() {
        if (socketPath == null) {
            return;
        }
        deletePath(socketPath);
    }

    private static void deletePath(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }

    private static void closeChannel(SocketChannel channel) {
        try {
            channel.close();
        } catch (IOException ignored) {
        }
    }

    private void drain(InputStream in) {
        Thread thread = new Thread(() -> {
            byte[] buffer = new byte[4096];
            try (InputStream stream = in) {
                int read;
                while ((read = stream.read(buffer)) >= 0) {
                    System.err.write(buffer, 0, read);
                }
            } catch (IOException ignored) {
            }
        }, PROCESS_NAME + "-output");
        thread.setDaemon(true);
        thread.start();
    }

    private static void writeFully(SocketChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private void readFully(SocketChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer);
            if (read < 0) {
                throw new IOException(PROCESS_NAME + " closed the connection unexpectedly");
            }
        }
    }

    private static String readUtf8(ByteBuffer buffer) {
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** An error response from a live provider; not a connection failure. */
    private static final class ProviderErrorException extends IOException {
        ProviderErrorException(String message) {
            super(message);
        }
    }

    /** A request that did not receive a response within its timeout. */
    private static final class ProviderTimeoutException extends IOException {
        ProviderTimeoutException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
