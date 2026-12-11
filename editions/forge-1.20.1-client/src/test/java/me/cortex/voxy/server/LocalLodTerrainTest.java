package me.cortex.voxy.server;

import me.cortex.voxy.common.config.section.LodSectionStorage;
import me.cortex.voxy.common.world.LodSectionSnapshot;
import me.cortex.voxy.common.world.SurfaceDataCoverage;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.SharedConstants;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalLodTerrainTest {
    @Test
    void sharesEachDimensionUntilItsLastLeaseClosesAndRefreshesOnlyThatReader(@TempDir Path directory) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        long key = WorldEngine.getWorldSectionId(0, 1, 0, 0);
        var subscriptions = new ConcurrentHashMap<ResourceKey<Level>, LocalLodTerrain.Reader>();
        var work = new ArrayDeque<Runnable>();
        Path mainPath = directory.resolve("overworld.sqlite");
        Path remotePath = directory.resolve("nether.sqlite");
        try (var mainStorage = new LodSectionStorage(mainPath); var remoteStorage = new LodSectionStorage(remotePath)) {
            long day = Mapper.airWithLight(0xf0);
            long nether = Mapper.airWithLight(9);
            mainStorage.commitColumn(1, List.of(section(key, day)));
            remoteStorage.commitColumn(1, List.of(section(key, nether)));

            var main = new LocalLodTerrain.Reader(Level.OVERWORLD, LodSectionStorage.openReadOnly(mainPath),
                    new Mapper(mainStorage), subscriptions, work::add);
            var remote = new LocalLodTerrain.Reader(Level.NETHER, LodSectionStorage.openReadOnly(remotePath),
                    new Mapper(remoteStorage), subscriptions, work::add);
            subscriptions.put(Level.OVERWORLD, main);
            subscriptions.put(Level.NETHER, remote);
            try (var player = main.lease(); var sameWorldPortal = main.lease(); var netherPortal = remote.lease()) {
                assertSame(player.world(), sameWorldPortal.world());
                assertNotSame(player.world(), netherPortal.world());
                var overworldSection = player.world().acquire(key);
                var netherSection = netherPortal.world().acquire(key);
                try {
                    assertEquals(day, overworldSection.copyData()[0]);
                    assertEquals(nether, netherSection.copyData()[0]);
                    player.stopUpdates();

                    long edited = Mapper.airWithLight(12);
                    remoteStorage.commitColumn(1, List.of(section(key, edited)));
                    subscriptions.get(Level.NETHER).queueRefresh(new long[]{key});
                    work.removeFirst().run();
                    assertEquals(day, overworldSection.copyData()[0]);
                    assertEquals(edited, netherSection.copyData()[0]);

                    long night = Mapper.airWithLight(0x20);
                    mainStorage.commitColumn(1, List.of(section(key, night)));
                    subscriptions.get(Level.OVERWORLD).queueRefresh(new long[]{key});
                    work.removeFirst().run();
                    assertEquals(night, overworldSection.copyData()[0]);
                } finally {
                    overworldSection.release();
                    netherSection.release();
                }
                player.close();
                assertTrue(main.active());
                // Terrain consumers may cache a section across the client dimension change.
                var retiring = sameWorldPortal.world();
                var borrowed = retiring.acquireIfExists(key);
                sameWorldPortal.close();
                try {
                    assertFalse(retiring.isLive());
                    assertThrows(IllegalStateException.class, () -> retiring.acquire(key));
                    assertEquals(Mapper.airWithLight(0x20), borrowed.copyData()[0]);
                } finally {
                    borrowed.release();
                }
                assertEquals(0, retiring.getActiveSectionCount());
                var retiredStorage = (LodSectionStorage) retiring.storage;
                assertThrows(IllegalStateException.class, () -> retiredStorage.read(key));
                assertFalse(subscriptions.containsKey(Level.OVERWORLD));
                assertTrue(remote.active());
            }
            assertTrue(subscriptions.isEmpty());
        }
    }

    private static LodSectionSnapshot section(long key, long firstCell) {
        var cells = new long[WorldSection.SECTION_VOLUME];
        cells[0] = firstCell;
        return new LodSectionSnapshot(key, (byte) 0, SurfaceDataCoverage.raw(0), cells);
    }
}
