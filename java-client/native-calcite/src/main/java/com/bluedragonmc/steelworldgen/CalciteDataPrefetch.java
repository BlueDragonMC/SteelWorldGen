package com.bluedragonmc.steelworldgen;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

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

        if (CalciteDataPrefetch.class.getClassLoader().getResource("META-INF/steelworldgen/provider-steel") != null) {
            throw new IOException(
                    "Both SteelMC and Calcite world generation providers are on the classpath; " +
                            "depend on exactly one of steelworldgen-native-steel or steelworldgen-native-calcite");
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
            status = process.waitFor();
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
            temp.toFile().deleteOnExit();
            Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
            if (!temp.toFile().setExecutable(true)) {
                throw new IOException("Failed to mark worldgen-provider executable: " + temp);
            }
            return temp;
        }
    }
}