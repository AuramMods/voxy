package me.cortex.voxy.common.world.other;

import me.cortex.voxy.common.config.section.LodSectionStorage;
import me.cortex.voxy.common.world.LodSectionSnapshot;
import me.cortex.voxy.common.world.SurfaceDataCoverage;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LodBlockExclusionTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void captureUsesLitAirWithoutAddingAnExcludedMapping(@TempDir Path temp) throws SQLException, ClassNotFoundException {
        try (var storage = new LodSectionStorage(temp.resolve("capture.sqlite"))) {
            var mapper = new Mapper(storage, Blocks.STRUCTURE_VOID);
            var excluded = Blocks.STRUCTURE_VOID.defaultBlockState();
            assertEquals(0, mapper.getIdForBlockState(excluded));
            assertEquals(Mapper.airWithLight(0x3f), mapper.getBaseId((byte) 0x3f, excluded, null));
            assertEquals(1, mapper.getBlockStateCount());
            assertEquals(1, mapper.getIdForBlockState(Blocks.STONE.defaultBlockState()));
        }
    }

    @Test
    void legacySectionsDropExcludedBlocksOnLoadAndRefresh(@TempDir Path temp) throws SQLException, ClassNotFoundException {
        var storage = new LodSectionStorage(temp.resolve("legacy.sqlite"));
        var legacyMapper = new Mapper(storage);
        int excluded = legacyMapper.getIdForBlockState(Blocks.STRUCTURE_VOID.defaultBlockState());
        int solid = legacyMapper.getIdForBlockState(Blocks.STONE.defaultBlockState());
        var mapper = new Mapper(storage, Blocks.STRUCTURE_VOID);
        var world = new WorldEngine(storage, null, mapper);
        try {
            long nearKey = WorldEngine.getWorldSectionId(0, 0, 0, 0);
            long coarseKey = WorldEngine.getWorldSectionId(1, 0, 0, 0);
            long gas = Mapper.composeMappingId((byte) 0x3f, excluded, 0);
            long stone = Mapper.composeMappingId((byte) 0x2f, solid, 0);
            long[] near = new long[WorldSection.SECTION_VOLUME];
            near[0] = gas;
            near[1] = stone;
            long[] coarse = new long[WorldSection.SECTION_VOLUME];
            coarse[0] = Mapper.makeSurfaceCarrier(gas);
            var nearSnapshot = new LodSectionSnapshot(nearKey, (byte) 0xff, SurfaceDataCoverage.raw(0), near);
            var coarseSnapshot = new LodSectionSnapshot(coarseKey, (byte) 1, SurfaceDataCoverage.raw(1), coarse);
            storage.commitColumn(0, List.of(nearSnapshot, coarseSnapshot));

            var nearSection = world.acquire(nearKey);
            var coarseSection = world.acquire(coarseKey);
            try {
                assertEquals(0, mapper.getIdForBlockState(Blocks.STRUCTURE_VOID.defaultBlockState()));
                assertEquals(gas, storage.read(nearKey).section().voxels()[0]);
                assertEquals(Mapper.airWithLight(0x3f), nearSection.copyData()[0]);
                assertEquals(stone, nearSection.copyData()[1]);
                assertEquals(1, nearSection.getNonEmptyBlockCount());
                assertEquals(Mapper.airWithLight(0x3f), coarseSection.copyData()[0]);
                assertEquals(1, coarseSection.getNonEmptyChildren());

                near[1] = Mapper.AIR;
                storage.commitColumn(0, List.of(nearSnapshot));
                world.refreshFromStorage(nearKey);
                assertEquals(Mapper.airWithLight(0x3f), nearSection.copyData()[0]);
                assertEquals(0, nearSection.getNonEmptyBlockCount());
                assertEquals(0, nearSection.getNonEmptyChildren());
            } finally {
                nearSection.release();
                coarseSection.release();
            }
        } finally {
            world.free();
        }
    }
}
