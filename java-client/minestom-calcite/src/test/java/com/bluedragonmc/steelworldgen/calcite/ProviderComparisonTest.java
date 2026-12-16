package com.bluedragonmc.steelworldgen.calcite;

import com.bluedragonmc.steelworldgen.Dimension;
import com.bluedragonmc.steelworldgen.ProviderServer;
import com.bluedragonmc.steelworldgen.WorldGenProvider;
import net.minestom.server.MinecraftServer;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.LightingChunk;
import net.minestom.server.instance.block.Block;
import net.minestom.server.world.DimensionType;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Generates the same small area with SteelMC and Calcite to make sure their
 * blocks and biomes are similar.
 */
class ProviderComparisonTest {
    private static final long SEED = 42L;
    private static final int RADIUS = 2;

    @Test void sameBlocksAndBiomesNearSpawn() throws Exception {
        MinecraftServer.init();

        try (ProviderServer steelServer = new ProviderServer(Path.of(System.getProperty("steel.provider")));
             ProviderServer calciteServer = new ProviderServer(Path.of(System.getProperty("calcite.provider")))) {
            Instance steel = MinecraftServer.getInstanceManager().createInstanceContainer();
            steel.setGenerator(WorldGenProvider.getGenerator(steelServer, SEED, Dimension.OVERWORLD));
            steel.setChunkSupplier(LightingChunk::new);

            Instance calcite = MinecraftServer.getInstanceManager().createInstanceContainer();
            calcite.setGenerator(WorldGenProvider.getGenerator(calciteServer, SEED, Dimension.OVERWORLD));
            calcite.setChunkSupplier(LightingChunk::new);

            DimensionType dimensionType = steel.getCachedDimensionType();

            for (int x = -RADIUS; x <= RADIUS; x++) {
                for (int z = -RADIUS; z <= RADIUS; z++) {
                    steel.loadChunk(x, z).join();
                    calcite.loadChunk(x, z).join();
                }
            }

        int compared = 0;
        int differing = 0;
        Map<String, Integer> differences = new HashMap<>();
        String firstDifference = null;
        for (int y = dimensionType.minY(); y < dimensionType.maxY(); y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    Block a = steel.getBlock(x, y, z);
                    Block b = calcite.getBlock(x, y, z);
                    compared++;
                    if (!a.equals(b)) {
                        differing++;
                        differences.merge(a.key().asString() + " -> " + b.key().asString(), 1, Integer::sum);
                        if (firstDifference == null) {
                            firstDifference = x + "," + y + "," + z + ": steel=" + a.key() + " calcite=" + b.key();
                        }
                    }
                }
            }
        }
        System.out.printf("Blocks compared: %d, differing: %d (%.3f%%)%n",
                compared, differing, 100.0 * differing / compared);
        System.out.println("First difference: " + firstDifference);
        differences.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(10)
                .forEach(e -> System.out.println("  " + e.getValue() + " x " + e.getKey()));
    
        Set<String> steelBiomes = new LinkedHashSet<>();
        Set<String> calciteBiomes = new LinkedHashSet<>();
        int biomeCells = 0;
        int biomeDifferences = 0;
        Map<String, Integer> biomeDifferencePairs = new HashMap<>();
        for (int y = dimensionType.minY(); y < dimensionType.maxY(); y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    var sa = steel.getBiome(x, y, z);
                    var ca = calcite.getBiome(x, y, z);
                    if (sa != null) steelBiomes.add(sa.key().asString());
                    if (ca != null) calciteBiomes.add(ca.key().asString());
                    if (sa != null && ca != null) {
                        biomeCells++;
                        if (!sa.key().equals(ca.key())) {
                            biomeDifferences++;
                            biomeDifferencePairs.merge(sa.key().asString() + " -> " + ca.key().asString(), 1, Integer::sum);
                            if (biomeDifferences <= 5) {
                                System.out.println("Biome difference at " + x + "," + y + "," + z
                                        + ": steel=" + sa.key() + " calcite=" + ca.key());
                            }
                        }
                    }
                }
            }
        }
        System.out.printf("Biome cells compared: %d, differing: %d%n", biomeCells, biomeDifferences);
        biomeDifferencePairs.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(10)
                .forEach(e -> System.out.println("  " + e.getValue() + " x " + e.getKey()));
        System.out.println("Steel biomes: " + steelBiomes);
        System.out.println("Calcite biomes: " + calciteBiomes);

        assertTrue(differing * 100L < compared * 10L,
                "Calcite and Steel should agree on almost every block near spawn; first difference: " + firstDifference);
        assertEquals(steelBiomes, calciteBiomes, "biome sets near spawn should match");
        assertTrue(biomeDifferences * 100L < biomeCells * 25L, "Calcite and Steel should agree on most biome cells");
        }
    }
}
