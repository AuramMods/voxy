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
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.BlockPos;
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
                if (target == here || level.isOutsideBuildHeight(BlockPos.getY(target))) continue;
                long key = SectionPos.blockToSection(target);
                if (neighbors.containsKey(key)) continue;
                var real = level.getChunkSource().getChunkNow(SectionPos.x(key), SectionPos.z(key));
                if (real == null || !real.isLightCorrect()) {
                    neighbors.put(key, null);
                    continue;
                }
                long column = ChunkPos.asLong(SectionPos.x(key), SectionPos.z(key));
                if (!heights.containsKey(column)) heights.put(column, ServerChunkSnapshot.heights(level, real));
                neighbors.put(key, ServerChunkSnapshot.copySection(level, real, SectionPos.y(key), heights.get(column)));
            }
        }
        return neighbors;
    }

    /** The column writer serializes edits. Read canonical LOD-0 cells under the same writer lock. */
    static void fill(WorldEngine world, VoxelizedSection section, LongUnaryOperator owner,
                     Long2ObjectOpenHashMap<ServerChunkSnapshot.Section> neighbors) {
        if (owner == null) return;
        var tiles = new Long2ObjectOpenHashMap<WorldSection>();
        boolean changed = false;
        try {
            for (int i = 0; i < 4096; i++) {
                long here = BlockPos.asLong((section.x << 4) + (i & 15), (section.y << 4) + (i >> 8),
                        (section.z << 4) + ((i >> 4) & 15));
                long target = owner.applyAsLong(here);
                if (target == here) continue;
                long previous = section.section[i];
                var live = neighbors == null ? null : neighbors.get(SectionPos.blockToSection(target));
                long sample;
                if (live != null) {
                    int x = BlockPos.getX(target) & 15, y = BlockPos.getY(target) & 15, z = BlockPos.getZ(target) & 15;
                    sample = world.getMapper().getBaseId(live.light().supply(x, y, z), live.blocks().get(x, y, z),
                            live.biomes().get(x >> 2, y >> 2, z >> 2));
                } else {
                    sample = read(world, tiles, target, -1L);
                }
                // An absent owner must not erase an already populated seam during a later edit.
                if (sample == -1L) sample = read(world, tiles, here, previous);
                if (sample == previous) continue;
                section.section[i] = sample;
                section.lvl0NonAirCount += (Mapper.isAir(previous) ? 1 : 0) - (Mapper.isAir(sample) ? 1 : 0);
                changed = true;
            }
            if (changed) WorldVoxilizedSectionMipper.mipSection(section, world.getMapper());
        } finally {
            for (var tile : tiles.values()) if (tile != null) tile.release();
        }
    }

    /** Repair an already stored neighbor in the same transaction as its newly available owner. */
    static void refresh(WorldEngine world, VoxelizedSection source, long targetSection, LongUnaryOperator owner,
                        VoxelizedSection scratch) {
        int sx = SectionPos.x(targetSection), sy = SectionPos.y(targetSection), sz = SectionPos.z(targetSection);
        var tile = world.acquireIfExists(0, sx >> 1, sy >> 1, sz >> 1);
        if (tile == null) return;
        int bx = sx << 4, by = sy << 4, bz = sz << 4;
        boolean changed = false;
        long sourceSection = SectionPos.asLong(source.x, source.y, source.z);
        scratch.setPosition(sx, sy, sz);
        scratch.lvl0NonAirCount = 0;
        try {
            int first = WorldSection.getIndex(bx & 31, by & 31, bz & 31);
            // LOD-0 coverage is stored per Minecraft section. Leave ungenerated terrain absent.
            if (!tile.getSurfaceData().isKnownVoxel(first)) return;
            long[] stored = tile._unsafeGetRawDataArray();
            for (int i = 0; i < 4096; i++) {
                int x = bx + (i & 15), y = by + (i >> 8), z = bz + ((i >> 4) & 15);
                long pos = owner.applyAsLong(BlockPos.asLong(x, y, z));
                long value = stored[WorldSection.getIndex(x & 31, y & 31, z & 31)];
                if (SectionPos.blockToSection(pos) == sourceSection) {
                    long canonical = source.get(0, BlockPos.getX(pos) & 15, BlockPos.getY(pos) & 15, BlockPos.getZ(pos) & 15);
                    changed |= value != canonical;
                    value = canonical;
                }
                scratch.section[i] = value;
                if (!Mapper.isAir(value)) scratch.lvl0NonAirCount++;
            }
        } finally {
            tile.release();
        }
        if (changed) {
            WorldVoxilizedSectionMipper.mipSection(scratch, world.getMapper());
            me.cortex.voxy.common.world.WorldUpdater.insertUpdate(world, scratch);
        }
    }

    private static long read(WorldEngine world, Long2ObjectOpenHashMap<WorldSection> tiles, long pos, long fallback) {
        int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
        long key = SectionPos.asLong(x >> 5, y >> 5, z >> 5);
        var tile = tiles.get(key);
        if (tile == null && !tiles.containsKey(key)) {
            tile = world.acquireIfExists(0, x >> 5, y >> 5, z >> 5);
            tiles.put(key, tile);
        }
        int index = WorldSection.getIndex(x & 31, y & 31, z & 31);
        return tile != null && tile.getSurfaceData().isKnownVoxel(index) ? tile._unsafeGetRawDataArray()[index] : fallback;
    }
}
