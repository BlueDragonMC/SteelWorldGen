package com.bluedragonmc.steelworldgen;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderServerTest {
    @Test void connectsToExternalServer() throws Exception {
        Path executable = extractTestBinary();
        try {
            int port;
            try (ServerSocket socket = new ServerSocket(0)) {
                port = socket.getLocalPort();
            }

            Process process = new ProcessBuilder(executable.toString(), "127.0.0.1:" + port).start();
            drain(process);
            try {
                try (ProviderServer server = new ProviderServer("127.0.0.1:" + port)) {
                    byte[] chunk = server.requestChunk(42, 0, 0);
                    assertTrue(chunk.length > 0, "chunk sections requested over TCP must not be empty");
                }
            } finally {
                process.destroy();
                process.waitFor();
            }
        } finally {
            Files.deleteIfExists(executable);
        }
    }

    @Test void requestsChunksForAllDimensions() throws Exception {
        try (ProviderServer server = new ProviderServer()) {
            byte[] overworld = server.requestChunk(42, 0, 0);
            assertTrue(overworld.length > 0, "overworld chunk sections must not be empty");

            byte[] nether = server.requestChunk(42, Dimension.NETHER, 0, 0);
            assertTrue(nether.length > 0, "nether chunk sections must not be empty");

            byte[] end = server.requestChunk(42, Dimension.THE_END, 0, 0);
            assertTrue(end.length > 0, "end chunk sections must not be empty");
        }
    }

    @Test void restartsOwnedProcessAfterCrash() throws Exception {
        try (ProviderServer server = new ProviderServer()) {
            byte[] before = server.requestChunk(42, 0, 0);
            assertTrue(before.length > 0, "server must generate chunks before the crash");

            Process original = server.process();
            original.destroy();
            assertTrue(original.waitFor(5, TimeUnit.SECONDS), "test process should exit on demand");

            byte[] after = server.requestChunk(42, 0, 0);
            assertTrue(after.length > 0, "request after a crash must succeed via a restarted process");
            assertTrue(server.process().isAlive(), "a replacement process must be running");
        }
    }

    @Test void stopsIdleOwnedProcessAndRestartsOnNextRequest() throws Exception {
        Path executable = extractTestBinary();
        try {
            try (ProviderServer server = new ProviderServer(executable, 500)) {
                byte[] before = server.requestChunk(42, 0, 0);
                assertTrue(before.length > 0, "server must generate chunks before idling");

                Process first = server.process();
                assertTrue(first.isAlive(), "the original provider process must be running");
                assertTrue(first.waitFor(5, TimeUnit.SECONDS), "an idle owned process must be stopped");

                byte[] after = server.requestChunk(42, 0, 0);
                assertTrue(after.length > 0, "request after an idle stop must succeed");
                Process second = server.process();
                assertTrue(second != first, "a fresh provider process must be started after idle shutdown");
                assertTrue(second.isAlive(), "the replacement process must be running");
            }
        } finally {
            Files.deleteIfExists(executable);
        }
    }

    private static Path extractTestBinary() throws IOException {
        try (InputStream in = ProviderServer.class.getResourceAsStream(ProviderServer.BINARY_RESOURCE)) {
            if (in == null) {
                throw new IOException("provider executable not found in test classpath");
            }
            Path temp = Files.createTempFile("worldgen-provider-test", "");
            Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
            temp.toFile().setExecutable(true);
            return temp;
        }
    }

    private static void drain(Process process) {
        Thread thread = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] buffer = new byte[4096];
                while (in.read(buffer) >= 0) {
                    // Discard to keep the process's stdout from blocking.
                }
            } catch (IOException ignored) {
            }
        });
        thread.setDaemon(true);
        thread.start();
    }
}
