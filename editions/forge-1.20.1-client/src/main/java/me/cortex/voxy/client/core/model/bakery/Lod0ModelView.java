package me.cortex.voxy.client.core.model.bakery;

import me.cortex.voxy.common.world.SurfaceWorldView;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

import java.util.function.IntFunction;

/** Worker-local block model context backed by stored Voxy voxels. */
public final class Lod0ModelView implements BlockAndTintGetter {
    private static final int QUERY_RADIUS = 2;

    private final SurfaceWorldView surface;
    private final Mapper mapper;
    private final IntFunction<Biome> biomes;
    private final int minY;
    private final int height;
    private final boolean skyLight;
    private BlockPos anchor;
    private long section;
    private int x0;
    private int y0;
    private int z0;
    private int sampledSections;
    private int missingSections;
    private boolean missingBlockInput;
    private boolean unsupported;

    public Lod0ModelView(SurfaceWorldView surface, Mapper mapper, IntFunction<Biome> biomes,
                         int minY, int height, boolean skyLight) {
        this.surface = surface;
        this.mapper = mapper;
        this.biomes = biomes;
        this.minY = minY;
        this.height = height;
        this.skyLight = skyLight;
    }

    public void beginSection() {
        var origin = this.surface.origin();
        if (origin.lvl != 0) throw new IllegalStateException("Block model context requires LOD0");
        this.section = origin.key;
        this.x0 = origin.x << 5;
        this.y0 = origin.y << 5;
        this.z0 = origin.z << 5;
        this.sampledSections = 0;
        this.missingSections = 0;
    }

    public BlockPos beginBlock(int index) {
        this.missingBlockInput = false;
        this.unsupported = false;
        this.anchor = new BlockPos(this.x0 + (index & 31), this.y0 + (index >>> 10), this.z0 + ((index >>> 5) & 31));
        return this.anchor;
    }

    public int sampledSections() {
        return this.sampledSections;
    }

    public int missingSections() {
        return this.missingSections;
    }

    public boolean completeBlockContext() {
        return !this.missingBlockInput && !this.unsupported;
    }

    public long sectionKey(int bit) {
        return sectionKey(this.section, bit);
    }

    public static long sectionKey(long center, int bit) {
        return WorldEngine.getWorldSectionId(0, WorldEngine.getX(center) + bit % 3 - 1,
                WorldEngine.getY(center) + bit / 9 - 1, WorldEngine.getZ(center) + bit / 3 % 3 - 1);
    }

    private long voxel(BlockPos position) {
        int y = position.getY();
        if (this.isOutsideBuildHeight(y)) return Mapper.AIR;
        if (Math.abs(position.getX() - this.anchor.getX()) > QUERY_RADIUS
                || Math.abs(y - this.anchor.getY()) > QUERY_RADIUS
                || Math.abs(position.getZ() - this.anchor.getZ()) > QUERY_RADIUS) {
            this.unsupported = true;
            return Mapper.AIR;
        }
        int x = position.getX() - this.x0;
        int z = position.getZ() - this.z0;
        y -= this.y0;
        int bit = ((x >> 5) + 1) + ((z >> 5) + 1) * 3 + ((y >> 5) + 1) * 9;
        int mask = 1 << bit;
        this.sampledSections |= mask;
        long voxel = this.surface.getKnownLod0(x, y, z);
        if (voxel == SurfaceWorldView.UNKNOWN_LOD0_VOXEL) {
            this.missingBlockInput = true;
            this.missingSections |= mask;
            return Mapper.AIR;
        }
        return voxel;
    }

    @Override
    public BlockState getBlockState(BlockPos position) {
        return this.mapper.getBlockStateFromBlockId(Mapper.getBlockId(this.voxel(position)));
    }

    @Override
    public FluidState getFluidState(BlockPos position) {
        return this.getBlockState(position).getFluidState();
    }

    @Override
    public BlockEntity getBlockEntity(BlockPos position) {
        if (this.getBlockState(position).hasBlockEntity()) this.unsupported = true;
        return null;
    }

    @Override
    public int getBlockTint(BlockPos position, ColorResolver resolver) {
        var biome = this.biomes.apply(Mapper.getBiomeId(this.voxel(position)));
        return resolver.getColor(biome, position.getX(), position.getZ());
    }

    @Override
    public int getMinBuildHeight() {
        return this.minY;
    }

    @Override
    public int getHeight() {
        return this.height;
    }

    @Override
    public float getShade(Direction direction, boolean shade) {
        if (!shade) return 1;
        return switch (direction) {
            case DOWN -> 0.5f;
            case UP -> 1;
            case NORTH, SOUTH -> 0.8f;
            case WEST, EAST -> 0.6f;
        };
    }

    @Override
    public int getBrightness(LightLayer layer, BlockPos position) {
        int light = Mapper.getLightId(this.voxel(position));
        return layer == LightLayer.SKY ? this.skyLight ? light & 15 : 0 : light >>> 4;
    }

    @Override
    public int getRawBrightness(BlockPos position, int skyDarken) {
        int light = Mapper.getLightId(this.voxel(position));
        return Math.max(light >>> 4, this.skyLight ? (light & 15) - skyDarken : 0);
    }

    @Override
    public LevelLightEngine getLightEngine() {
        throw new UnsupportedOperationException("LOD0 model views expose packed light samples");
    }
}
