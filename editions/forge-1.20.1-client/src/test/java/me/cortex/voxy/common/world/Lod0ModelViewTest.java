package me.cortex.voxy.common.world;

import me.cortex.voxy.client.core.model.bakery.Lod0ModelView;
import me.cortex.voxy.common.config.section.LodSectionStorage;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

class Lod0ModelViewTest {
    @Test
    void resolvesNegativeAndThreeAxisBoundaryCoordinatesAndRecordsDependencies(@TempDir Path temp)
            throws SQLException, ClassNotFoundException {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var world = new WorldEngine(new LodSectionStorage(temp.resolve("context.sqlite")));
        var origin = world.acquire(WorldEngine.getWorldSectionId(0, -2, -1, -2));
        var neighbor = world.acquire(WorldEngine.getWorldSectionId(0, -1, 0, -1));
        try {
            var glass = Blocks.GLASS.defaultBlockState();
            int id = world.getMapper().getIdForBlockState(glass);
            neighbor.data[0] = Mapper.composeMappingId((byte) 0xA7, id, 0);
            try (var surface = new SurfaceWorldView().open(world, origin)) {
                var view = new Lod0ModelView(surface, world.getMapper(), ignored -> null, -64, 384, true);
                view.beginSection();
                var position = view.beginBlock(WorldSection.getIndex(31, 31, 31));
                assertEquals(new BlockPos(-33, -1, -33), position);
                var diagonal = position.offset(1, 1, 1);
                assertSame(glass, view.getBlockState(diagonal));
                assertEquals(7, view.getBrightness(LightLayer.SKY, diagonal));
                assertEquals(10, view.getBrightness(LightLayer.BLOCK, diagonal));
                assertTrue(view.completeBlockContext());
                assertEquals(1 << 26, view.sampledSections());
                assertEquals(neighbor.key, view.sectionKey(26));
                assertEquals(0, view.missingSections());
            }
            assertEquals(1, neighbor.getRefCount());
        } finally {
            neighbor.release();
            origin.release();
            world.free();
        }
    }

    @Test
    void distinguishesKnownAirFromAnUncoveredTileAndLimitsProviderReads(@TempDir Path temp)
            throws SQLException, ClassNotFoundException {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var world = new WorldEngine(new LodSectionStorage(temp.resolve("coverage.sqlite")));
        var origin = world.acquire(WorldEngine.getWorldSectionId(0, 0, 0, 0));
        try {
            origin.surfaceData = SurfaceDataCoverage.legacy(0).withKnownInput(0, 0, 0);
            try (var surface = new SurfaceWorldView().open(world, origin)) {
                var view = new Lod0ModelView(surface, world.getMapper(), ignored -> null, 0, 64, true);
                view.beginSection();
                var known = view.beginBlock(WorldSection.getIndex(15, 0, 0));
                assertSame(Blocks.AIR.defaultBlockState(), view.getBlockState(known));
                assertTrue(view.completeBlockContext());
                assertSame(Blocks.AIR.defaultBlockState(), view.getBlockState(known.below()));
                assertTrue(view.completeBlockContext());
                assertSame(Blocks.AIR.defaultBlockState(), view.getBlockState(known.east()));
                assertFalse(view.completeBlockContext());
                assertEquals(1 << 13, view.missingSections());

                var boundary = view.beginBlock(WorldSection.getIndex(0, 0, 0));
                assertSame(Blocks.AIR.defaultBlockState(), view.getBlockState(boundary.west()));
                assertFalse(view.completeBlockContext());
                assertEquals((1 << 13) | (1 << 12), view.missingSections());
                assertEquals(WorldEngine.getWorldSectionId(0, -1, 0, 0), view.sectionKey(12));

                view.beginBlock(WorldSection.getIndex(0, 0, 0));
                view.getBlockState(boundary.east(3));
                assertFalse(view.completeBlockContext());
                assertEquals((1 << 13) | (1 << 12), view.sampledSections());
            }
        } finally {
            origin.release();
            world.free();
        }
    }
}
