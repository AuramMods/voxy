package me.cortex.voxy.server;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.LongFunction;
import java.util.function.LongUnaryOperator;
import java.util.function.ToDoubleBiFunction;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.WorldUpdater;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.InterModProcessEvent;

@Mod.EventBusSubscriber(modid = "voxy", bus = Mod.EventBusSubscriber.Bus.MOD)
public final class PlanetSectionSamples {
    private static final long UNKNOWN = -1L;
    private static final Direction[] HORIZONTAL = {Direction.EAST, Direction.WEST, Direction.SOUTH, Direction.NORTH};

    private static Function<ChunkGenerator, LongFunction<LongUnaryOperator>> layouts = generator -> null;

    private static Function<ChunkGenerator, BiConsumer<BlockPos, LongConsumer>> images = generator -> null;

    static BiConsumer<BlockPos, LongConsumer> paddedColumns(ChunkGenerator generator) {
        return images.apply(generator);
    }

    private static Function<ChunkGenerator, BiConsumer<Long, LongConsumer>> sections = generator -> null;

    static BiConsumer<Long, LongConsumer> paddedSections(ChunkGenerator generator) {
        return sections.apply(generator);
    }

    private static Function<ChunkGenerator, ToDoubleBiFunction<Vec3, AABB>> streamDistances = generator -> null;

    static ToDoubleBiFunction<Vec3, AABB> streamDistance(ChunkGenerator generator) {
        return streamDistances.apply(generator);
    }

    private static BiFunction<ServerLevel, Vec3, Map<AABB, Vec3>> terrainViews = (level, observer) -> null;

    static Map<AABB, Vec3> terrainViews(ServerLevel level, Vec3 observer) {
        return terrainViews.apply(level, observer);
    }

    private PlanetSectionSamples() {}

    @SubscribeEvent
    @SuppressWarnings("unchecked")
    public static void connect(InterModProcessEvent event) {
        event.getIMCStream("cubism_padded_sections_v1"::equals)
                .filter(message -> message.senderModId().equals("cubism"))
                .forEach(message -> sections = (Function<ChunkGenerator, BiConsumer<Long, LongConsumer>>)
                        message.messageSupplier().get());
        event.getIMCStream("cubism_padded_columns_v1"::equals)
                .filter(message -> message.senderModId().equals("cubism"))
                .forEach(message -> images = (Function<ChunkGenerator, BiConsumer<BlockPos, LongConsumer>>)
                        message.messageSupplier().get());
        event.getIMCStream("cubism_section_distance_v1"::equals)
                .filter(message -> message.senderModId().equals("cubism"))
                .forEach(message -> streamDistances = (Function<ChunkGenerator, ToDoubleBiFunction<Vec3, AABB>>)
                        message.messageSupplier().get());
        event.getIMCStream("cubism_terrain_views_v1"::equals)
                .filter(message -> message.senderModId().equals("cubism"))
                .forEach(message -> terrainViews = (BiFunction<ServerLevel, Vec3, Map<AABB, Vec3>>)
                        message.messageSupplier().get());
        event.getIMCStream("cubism_section_owners_v1"::equals)
                .filter(message -> message.senderModId().equals("cubism"))
                .forEach(message -> layouts = (Function<ChunkGenerator, LongFunction<LongUnaryOperator>>)
                        message.messageSupplier().get());
    }

    static LongFunction<LongUnaryOperator> forGenerator(ChunkGenerator generator) {
        return layouts.apply(generator);
    }

    static Long2ObjectOpenHashMap<ServerChunkSnapshot.Section> capture(ServerLevel level, LevelChunk chunk,
            LongFunction<LongUnaryOperator> owners) {
        var neighbors = new Long2ObjectOpenHashMap<ServerChunkSnapshot.Section>();
        var heights = new Long2ObjectOpenHashMap<int[]>();
        int bx = chunk.getPos().getMinBlockX(), bz = chunk.getPos().getMinBlockZ();
        for (int sy = chunk.getMinSection(); sy < chunk.getMaxSection(); sy++) {
            var owner = owners.apply(SectionPos.asLong(chunk.getPos().x, sy, chunk.getPos().z));
            if (owner == null) continue;
            for (int i = 0; i < 4096; i++) {
                long here = BlockPos.asLong(bx + (i & 15), (sy << 4) + (i >> 8), bz + ((i >> 4) & 15));
                long target = owner.applyAsLong(here);
                if (target == here) continue;
                captureSection(level, chunk, target, neighbors, heights);
                if (owned(owner, BlockPos.offset(here, Direction.DOWN))) continue;
                long below = BlockPos.offset(target, Direction.DOWN);
                if (owned(owner, below)) {
                    captureSection(level, chunk, below, neighbors, heights);
                } else {
                    for (var direction : HORIZONTAL) {
                        long beside = BlockPos.offset(here, direction);
                        long above = BlockPos.offset(beside, Direction.UP);
                        if (!owned(owner, beside) || !owned(owner, above)) continue;
                        captureSection(level, chunk, beside, neighbors, heights);
                        captureSection(level, chunk, above, neighbors, heights);
                    }
                }
            }
        }
        return neighbors;
    }

    private static void captureSection(ServerLevel level, LevelChunk chunk, long pos,
            Long2ObjectOpenHashMap<ServerChunkSnapshot.Section> neighbors, Long2ObjectOpenHashMap<int[]> heights) {
        if (level.isOutsideBuildHeight(BlockPos.getY(pos))) return;
        long key = SectionPos.blockToSection(pos);
        int x = SectionPos.x(key), z = SectionPos.z(key);
        if ((x == chunk.getPos().x && z == chunk.getPos().z) || neighbors.containsKey(key)) return;
        var real = level.getChunkSource().getChunkNow(x, z);
        if (real == null || !real.isLightCorrect()) {
            neighbors.put(key, null);
            return;
        }
        long column = ChunkPos.asLong(x, z);
        if (!heights.containsKey(column)) heights.put(column, ServerChunkSnapshot.heights(level, real));
        neighbors.put(key, ServerChunkSnapshot.copySection(level, real, SectionPos.y(key), heights.get(column)));
    }

    /** The column writer serializes edits. Padding samples only canonical inputs under that same lock. */
    static void fill(Samples samples, VoxelizedSection section, LongUnaryOperator owner) {
        if (owner == null) return;
        boolean changed = false;
        for (int i = 0; i < 4096; i++) {
            long here = BlockPos.asLong((section.x << 4) + (i & 15), (section.y << 4) + (i >> 8),
                    (section.z << 4) + ((i >> 4) & 15));
            long target = owner.applyAsLong(here);
            if (target == here) continue;
            long previous = section.section[i];
            long sample = samples.padding(owner, here, target);
            // Missing canonical data must not erase already populated padding.
            if (sample == UNKNOWN) sample = samples.cached(here, previous);
            if (sample == previous) continue;
            section.section[i] = sample;
            section.lvl0NonAirCount += (Mapper.isAir(previous) ? 1 : 0) - (Mapper.isAir(sample) ? 1 : 0);
            changed = true;
        }
        if (changed) WorldVoxilizedSectionMipper.mipSection(section, samples.mapper);
    }

    /** Repair an already stored neighbor in the same transaction as the edited column. */
    static void refresh(Samples samples, long targetSection, LongUnaryOperator owner,
                        VoxelizedSection scratch) {
        if (owner == null) return;
        int sx = SectionPos.x(targetSection), sy = SectionPos.y(targetSection), sz = SectionPos.z(targetSection);
        var tile = samples.tile(sx >> 1, sy >> 1, sz >> 1);
        if (tile == null) return;
        int bx = sx << 4, by = sy << 4, bz = sz << 4;
        int first = WorldSection.getIndex(bx & 31, by & 31, bz & 31);
        // LOD-0 coverage is stored per Minecraft section. Leave ungenerated terrain absent.
        if (!tile.getSurfaceData().isKnownVoxel(first)) return;
        boolean changed = false;
        scratch.setPosition(sx, sy, sz);
        scratch.lvl0NonAirCount = 0;
        long[] stored = tile._unsafeGetRawDataArray();
        for (int i = 0; i < 4096; i++) {
            int x = bx + (i & 15), y = by + (i >> 8), z = bz + ((i >> 4) & 15);
            long here = BlockPos.asLong(x, y, z);
            long target = owner.applyAsLong(here);
            long value = stored[WorldSection.getIndex(x & 31, y & 31, z & 31)];
            if (target != here && samples.dependsOnColumn(owner, here, target)) {
                long sample = samples.padding(owner, here, target);
                if (sample != UNKNOWN) {
                    changed |= value != sample;
                    value = sample;
                }
            }
            scratch.section[i] = value;
            if (!Mapper.isAir(value)) scratch.lvl0NonAirCount++;
        }
        if (changed) {
            WorldVoxilizedSectionMipper.mipSection(scratch, samples.mapper);
            WorldUpdater.insertUpdate(samples.world, scratch);
        }
    }

    private static boolean owned(LongUnaryOperator owner, long pos) {
        return owner.applyAsLong(pos) == pos;
    }

    static final class Samples implements AutoCloseable {
        private final WorldEngine world;
        private final Mapper mapper;
        private final ServerChunkSnapshot.Prepared column;
        private final int minSection;
        private final Long2ObjectOpenHashMap<WorldSection> tiles = new Long2ObjectOpenHashMap<>();

        Samples(WorldEngine world, ServerChunkSnapshot.Prepared column) {
            this.world = world;
            this.mapper = world.getMapper();
            this.column = column;
            this.minSection = column.sections()[0].y;
        }

        private boolean inColumn(long pos) {
            return (BlockPos.getX(pos) >> 4) == this.column.position().x
                    && (BlockPos.getZ(pos) >> 4) == this.column.position().z;
        }

        private boolean dependsOnColumn(LongUnaryOperator owner, long here, long target) {
            // The direct fluid sample is below the owner, in the same column.
            if (this.inColumn(target)) return true;
            if (owned(owner, BlockPos.offset(here, Direction.DOWN)) || owned(owner, BlockPos.offset(target, Direction.DOWN))) return false;
            for (var direction : HORIZONTAL) {
                long beside = BlockPos.offset(here, direction);
                if (this.inColumn(beside) && owned(owner, beside)) return true;
            }
            return false;
        }

        private long padding(LongUnaryOperator owner, long here, long target) {
            long sample = this.canonical(target);
            if (sample == UNKNOWN || !Mapper.isAir(sample) || owned(owner, BlockPos.offset(here, Direction.DOWN))) return sample;

            long below = BlockPos.offset(target, Direction.DOWN);
            long fluid = owned(owner, below) ? this.canonical(below) : this.fluidBeside(owner, here);
            if (fluid == UNKNOWN) return UNKNOWN;
            if (Mapper.isAir(fluid)) return sample;
            var state = this.mapper.getBlockStateFromBlockId(Mapper.getBlockId(fluid)).getFluidState();
            if (state.isEmpty()) return sample;
            int block = this.mapper.getIdForBlockState(state.createLegacyBlock());
            return Mapper.withBlockBiome(sample, block, Mapper.getBiomeId(sample));
        }

        // Leave the top layer exposed when the diagonal below the owner belongs to this face.
        private long fluidBeside(LongUnaryOperator owner, long here) {
            boolean missing = false;
            for (var direction : HORIZONTAL) {
                long beside = BlockPos.offset(here, direction);
                long above = BlockPos.offset(beside, Direction.UP);
                if (!owned(owner, beside) || !owned(owner, above)) continue;
                long lower = this.canonical(beside);
                if (lower != UNKNOWN && !this.hasFluid(lower)) continue;
                long upper = this.canonical(above);
                if (upper != UNKNOWN && !this.hasFluid(upper)) continue;
                if (lower != UNKNOWN && upper != UNKNOWN) return lower;
                missing = true;
            }
            return missing ? UNKNOWN : 0;
        }

        private boolean hasFluid(long sample) {
            return !Mapper.isAir(sample)
                    && !this.mapper.getBlockStateFromBlockId(Mapper.getBlockId(sample)).getFluidState().isEmpty();
        }

        private long canonical(long pos) {
            int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
            int sx = x >> 4, sy = y >> 4, sz = z >> 4;
            int slot = sy - this.minSection;
            if (slot < 0 || slot >= this.column.sections().length) return 0;
            if (this.inColumn(pos)) {
                return this.column.sections()[slot].get(0, x & 15, y & 15, z & 15);
            }
            var neighbors = this.column.neighbors;
            var live = neighbors == null ? null : neighbors.get(SectionPos.asLong(sx, sy, sz));
            if (live == null) return this.cached(pos, UNKNOWN);
            x &= 15;
            y &= 15;
            z &= 15;
            return this.mapper.getBaseId(live.light().supply(x, y, z), live.blocks().get(x, y, z),
                    live.biomes().get(x >> 2, y >> 2, z >> 2));
        }

        private WorldSection tile(int x, int y, int z) {
            long key = SectionPos.asLong(x, y, z);
            if (!this.tiles.containsKey(key)) this.tiles.put(key, this.world.acquireIfExists(0, x, y, z));
            return this.tiles.get(key);
        }

        private long cached(long pos, long fallback) {
            int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
            var tile = this.tile(x >> 5, y >> 5, z >> 5);
            int index = WorldSection.getIndex(x & 31, y & 31, z & 31);
            return tile != null && tile.getSurfaceData().isKnownVoxel(index) ? tile._unsafeGetRawDataArray()[index] : fallback;
        }

        @Override
        public void close() {
            for (var tile : this.tiles.values()) if (tile != null) tile.release();
        }
    }
}
