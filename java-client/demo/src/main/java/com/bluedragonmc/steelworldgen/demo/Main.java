package com.bluedragonmc.steelworldgen.demo;

import com.bluedragonmc.steelworldgen.Dimension;
import com.bluedragonmc.steelworldgen.WorldGenProvider;
import net.minestom.server.MinecraftServer;
import net.minestom.server.command.builder.Command;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.GameMode;
import net.minestom.server.entity.Player;
import net.minestom.server.event.player.AsyncPlayerConfigurationEvent;
import net.minestom.server.instance.Chunk;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.LightingChunk;
import net.minestom.server.world.DimensionType;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public class Main {
    private static final int SPAWN_RADIUS_CHUNKS = 10;

    static void main() {
        MinecraftServer server = MinecraftServer.init();

        System.out.println("World generator: " + System.getProperty("worldgen.provider", "steel"));

        Instance overworld = MinecraftServer.getInstanceManager().createInstanceContainer();
        overworld.setGenerator(WorldGenProvider.getGenerator(42L));
        overworld.setChunkSupplier(LightingChunk::new);

        Instance nether = MinecraftServer.getInstanceManager().createInstanceContainer(DimensionType.THE_NETHER);
        nether.setGenerator(WorldGenProvider.getGenerator(42L, Dimension.NETHER));
        nether.setChunkSupplier(LightingChunk::new);

        Instance theEnd = MinecraftServer.getInstanceManager().createInstanceContainer(DimensionType.THE_END);
        theEnd.setGenerator(WorldGenProvider.getGenerator(42L, Dimension.THE_END));
        theEnd.setChunkSupplier(LightingChunk::new);

        pregenerateSpawnArea(overworld);

        MinecraftServer.getGlobalEventHandler().addListener(AsyncPlayerConfigurationEvent.class, (event) -> {
            event.setSpawningInstance(overworld);
            event.getPlayer().setRespawnPoint(new Pos(0, 64, 0));
            event.getPlayer().setGameMode(GameMode.SPECTATOR);
        });

        Command overworldCommand = new Command("overworld");
        overworldCommand.setDefaultExecutor((sender, _) -> {
            if (!(sender instanceof Player p)) return;
            p.setInstance(overworld);
        });

        Command netherCommand = new Command("nether");
        netherCommand.setDefaultExecutor((sender, _) -> {
            if (!(sender instanceof Player p)) return;
            p.setInstance(nether);
        });

        Command theEndCommand = new Command("end");
        theEndCommand.setDefaultExecutor((sender, _) -> {
            if (!(sender instanceof Player p)) return;
            p.setInstance(theEnd);
        });

        MinecraftServer.getCommandManager().register(overworldCommand, netherCommand, theEndCommand);

        server.start("0.0.0.0", 25565);
    }

    private static void pregenerateSpawnArea(Instance instance) {
        int side = SPAWN_RADIUS_CHUNKS * 2 + 1;
        int total = side * side;

        System.out.printf("Preparing spawn area: %d chunks (%dx%d) around chunk (0, 0)\n", total, side, side);

        long start = System.nanoTime();

        List<CompletableFuture<Chunk>> futures = new ArrayList<>(total);
        for (int cx = -SPAWN_RADIUS_CHUNKS; cx <= SPAWN_RADIUS_CHUNKS; cx++) {
            for (int cz = -SPAWN_RADIUS_CHUNKS; cz <= SPAWN_RADIUS_CHUNKS; cz++) {
                futures.add(instance.loadChunk(cx, cz));
            }
        }
        List<Chunk> chunks = futures.stream().map(CompletableFuture::join).toList();

        LightingChunk.relight(instance, chunks);

        double elapsedSecs = (System.nanoTime() - start) / 1e9;

        System.out.printf("Spawn area prepared: %d chunks in %.2fs (%.1f chunks/s)\n",
                total, elapsedSecs, total / elapsedSecs);
    }
}
