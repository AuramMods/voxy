package me.cortex.voxy.client.core.model.bakery;

import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import net.minecraftforge.client.model.data.ModelData;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Resolves the supported Forge connected models against a Voxy LOD0 neighborhood. */
public final class ConnectedTextureModel {
    private static final Set<String> CONTEXTUAL_MODELS = Set.of(
            "com.simibubi.create.foundation.block.connected.CTModel",
            "net.joefoxe.hexerei.block.connected.CTModel",
            "com.leclowndu93150.thaumaturge.client.model.connected.AbstractConnectedModel",
            "slimeknights.mantle.client.model.connected.ConnectedModel$Baked");
    private static final Direction[] SIDES = {
            Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST, null
    };
    private static final ClassValue<Boolean> SUPPORTED = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (; type != null; type = type.getSuperclass()) {
                if (CONTEXTUAL_MODELS.contains(type.getName())) return true;
            }
            return false;
        }
    };

    private ConnectedTextureModel() {}

    public static boolean supports(BakedModel model) {
        return SUPPORTED.get(model.getClass());
    }

    /** Quad data is copied once so a provider's scratch arrays cannot mutate a queued bake. */
    public static final class LayeredQuad {
        private final RenderType layer;
        private final BakedQuad quad;
        private final int hash;

        LayeredQuad(RenderType layer, BakedQuad quad) {
            this.layer = layer;
            this.quad = new BakedQuad(quad.getVertices().clone(), quad.getTintIndex(), quad.getDirection(),
                    quad.getSprite(), quad.isShade(), quad.hasAmbientOcclusion());
            this.hash = 31 * Arrays.hashCode(this.quad.getVertices())
                    + Objects.hash(layer, quad.getSprite(), quad.getTintIndex(), quad.isShade());
        }

        RenderType layer() { return this.layer; }
        BakedQuad quad() { return this.quad; }

        @Override
        public int hashCode() {
            return this.hash;
        }

        @Override
        public boolean equals(Object object) {
            return object instanceof LayeredQuad other && this.hash == other.hash
                    && this.layer == other.layer && this.quad.getSprite() == other.quad.getSprite()
                    && this.quad.getTintIndex() == other.quad.getTintIndex()
                    && this.quad.isShade() == other.quad.isShade()
                    && Arrays.equals(this.quad.getVertices(), other.quad.getVertices());
        }
    }

    public record Face(List<LayeredQuad> quads) {
        public Face {
            quads = List.copyOf(quads);
        }
    }

    /** Returns faces in Minecraft direction order or null when an input is unavailable. */
    public static Face[] resolve(BakedModel model, BlockState state, Lod0ModelView view, int voxelIndex) {
        var position = view.beginBlock(voxelIndex);
        var data = model.getModelData(view, position, state, ModelData.EMPTY);
        if (!view.completeBlockContext()) return null;
        long seed = state.getSeed(position);
        var random = new SingleThreadedRandomSource(seed);
        var faces = new ArrayList<List<LayeredQuad>>(6);
        for (int face = 0; face < 6; face++) faces.add(new ArrayList<>());
        for (var layer : model.getRenderTypes(state, random, data)) {
            for (var side : SIDES) {
                random.setSeed(seed);
                for (var quad : model.getQuads(state, side, random, data, layer)) {
                    faces.get(quad.getDirection().ordinal()).add(new LayeredQuad(layer, quad));
                }
            }
        }
        var result = new Face[6];
        for (int face = 0; face < 6; face++) result[face] = new Face(faces.get(face));
        return result;
    }
}
