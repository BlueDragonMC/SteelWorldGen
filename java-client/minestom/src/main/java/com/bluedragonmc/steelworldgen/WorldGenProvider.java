package com.bluedragonmc.steelworldgen;

import java.util.Objects;
import net.minestom.server.instance.generator.Generator;

/**
 * Starts and manages the external world generation provider process.
 *
 * <p>The provider is chosen by the runtime dependency: add either
 * {@code steelworldgen-native-steel} for SteelMC or
 * {@code steelworldgen-native-calcite} for Calcite.
 */
public final class WorldGenProvider {

    private static final Object lock = new Object();
    private static ProviderServer server;

    public static void startServer() {
        getOrStartServer();
    }

    private static ProviderServer getOrStartServer() {
        synchronized (lock) {
            if (server == null) {
                try {
                    server = new ProviderServer();
                } catch (Exception e) {
                    throw new RuntimeException("Failed to start world generation provider", e);
                }
            }
            return server;
        }
    }

    /**
     * Connects to an already-running provider at {@code endpoint}, a Unix socket path or
     * an {@code IP:port} pair, instead of starting the embedded executable.
     */
    public static void useServer(String endpoint) {
        synchronized (lock) {
            closeServer();
            try {
                server = new ProviderServer(endpoint);
            } catch (Exception e) {
                throw new RuntimeException(
                        "Failed to connect to world generation provider at " + endpoint, e);
            }
        }
    }

    /**
     * Returns an overworld chunk generator for the given seed. Shorthand for
     * {@code getGenerator(seed, Dimension.OVERWORLD)}.
     */
    public static Generator getGenerator(long seed) {
        return getGenerator(seed, Dimension.OVERWORLD);
    }

    /**
     * Returns a chunk generator for the given seed and dimension.
     */
    public static Generator getGenerator(long seed, Dimension dimension) {
        ProviderServer current = getOrStartServer();
        return new ProviderWorldGenerator(seed, dimension, current);
    }

    /**
     * Returns a chunk generator backed by an explicit provider server rather than the
     * shared process this class manages.
     */
    public static Generator getGenerator(ProviderServer server, long seed, Dimension dimension) {
        return new ProviderWorldGenerator(seed, dimension, Objects.requireNonNull(server, "server"));
    }

    public static void closeServer() {
        synchronized (lock) {
            if (server != null) {
                server.close();
                server = null;
            }
        }
    }
}
