package com.bluedragonmc.steelworldgen;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Downloads and verifies the Minecraft vanilla data archive that Calcite needs at runtime.
 *
 * <p>Run it with the native-calcite artifact on the classpath:
 *
 * <pre>{@code
 * java -cp app.jar com.bluedragonmc.steelworldgen.CalciteDataPrefetch /data/vanilla.data
 * }</pre>
 *
 * <p>With no path argument, the provider uses its normal data location: {@code CALCITE_DATA},
 * {@code CALCITE_CACHE}, or the user cache directory.
 */
public final class CalciteDataPrefetch {
    /** JAR resource holding the calcite-provider executable. */
    private static final String BINARY_RESOURCE = "/native/worldgen-provider";

    private CalciteDataPrefetch() {
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length > 1 || (args.length == 1 && (args[0].equals("-h") || args[0].equals("--help")))) {
            System.err.println("usage: CalciteDataPrefetch [DATA_FILE]");
            if (args.length > 1) {
                System.exit(2);
            }
            return;
        }

        ClassLoader loader = CalciteDataPrefetch.class.getClassLoader();
        boolean steel = loader.getResource("META-INF/steelworldgen/provider-steel") != null;
        boolean calcite = loader.getResource("META-INF/steelworldgen/provider-calcite") != null;
        if (steel && calcite) {
            throw new IOException(
                    "Both SteelMC and Calcite world generation providers are on the classpath; " +
                            "depend on exactly one of steelworldgen-native-steel or steelworldgen-native-calcite");
        }
        if (!calcite) {
            throw new IOException(
                    "Calcite provider executable not found in JAR: " + BINARY_RESOURCE +
                            " (add steelworldgen-native-calcite)");
        }
        Path executable = extract();
        int status;
        try {
            List<String> command = new ArrayList<>();
            command.add(executable.toString());
            command.add("--fetch-data");
            if (args.length == 1) {
                command.add(args[0]);
            }
            Process process = new ProcessBuilder(command).inheritIO().start();
            try {
                status = process.waitFor();
            } catch (InterruptedException e) {
                process.destroy();
                try {
                    if (!process.waitFor(5, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                    }
                } catch (InterruptedException ignored) {
                    process.destroyForcibly();
                }
                Thread.currentThread().interrupt();
                throw e;
            }
        } finally {
            Files.deleteIfExists(executable);
        }
        if (status != 0) {
            System.exit(status);
        }
    }

    private static Path extract() throws IOException {
        try (InputStream in = CalciteDataPrefetch.class.getResourceAsStream(BINARY_RESOURCE)) {
            if (in == null) {
                throw new IOException("World generation provider executable not found in JAR: " + BINARY_RESOURCE);
            }
            Path temp = Files.createTempFile("worldgen-provider", "");
            try {
                Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
                if (!temp.toFile().setExecutable(true)) {
                    throw new IOException("Failed to mark worldgen-provider executable: " + temp);
                }
                return temp;
            } catch (IOException | RuntimeException e) {
                Files.deleteIfExists(temp);
                throw e;
            }
        }
    }
}