package com.bluedragonmc.steelworldgen.calcite;

import com.bluedragonmc.steelworldgen.WorldGenProvider;
import com.bluedragonmc.steelworldgen.Dimension;
import net.kyori.adventure.key.Key;
import net.minestom.server.MinecraftServer;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.LightingChunk;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class CalciteEndToEndTest {
    @AfterAll
    static void shutdown() {
        WorldGenProvider.closeServer();
    }

    @Test void loadsChunksInEveryDimension() {
        MinecraftServer.init();
        Instance overworld = MinecraftServer.getInstanceManager().createInstanceContainer();
        overworld.setGenerator(WorldGenProvider.getGenerator(42L));
        overworld.setChunkSupplier(LightingChunk::new);
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                overworld.loadChunk(x, z).join();
            }
        }
        assertTrue(hasTerrain(overworld, 0, 0), "overworld chunk (0,0) must contain solid terrain");

        Instance nether = MinecraftServer.getInstanceManager().createInstanceContainer(
                MinecraftServer.getDimensionTypeRegistry().getKey(Key.key("minecraft:the_nether")));
        nether.setGenerator(WorldGenProvider.getGenerator(42L, Dimension.NETHER));
        nether.loadChunk(0, 0).join();
        assertTrue(hasTerrain(nether, 0, 0, 0, 128), "nether chunk (0,0) must contain solid terrain");

        Instance end = MinecraftServer.getInstanceManager().createInstanceContainer(
                MinecraftServer.getDimensionTypeRegistry().getKey(Key.key("minecraft:the_end")));
        end.setGenerator(WorldGenProvider.getGenerator(42L, Dimension.THE_END));
        end.loadChunk(0, 0).join();
        assertTrue(hasTerrain(end, 0, 0, 0, 128), "end chunk (0,0) must contain solid terrain");
    }

    private static boolean hasTerrain(Instance instance, int chunkX, int chunkZ) {
        return hasTerrain(instance, chunkX, chunkZ, -64, 320);
    }

    private static boolean hasTerrain(Instance instance, int chunkX, int chunkZ, int minY, int maxY) {
        for (int y = minY; y < maxY; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (!instance.getBlock(chunkX * 16 + x, y, chunkZ * 16 + z).air()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
