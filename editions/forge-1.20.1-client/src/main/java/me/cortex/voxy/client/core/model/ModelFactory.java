package me.cortex.voxy.client.core.model;

import me.cortex.voxy.client.config.VoxyConfig;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.model.bakery.ConnectedTextureModel;
import me.cortex.voxy.client.core.model.bakery.Lod0ModelView;
import me.cortex.voxy.client.core.model.bakery.SoftwareModelTextureBakery;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.world.SurfaceWorldView;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColor;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

//? if forge
import net.minecraftforge.registries.ForgeRegistries;

import java.lang.invoke.VarHandle;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static me.cortex.voxy.client.core.model.ModelStore.MODEL_SIZE;
import static org.lwjgl.opengl.ARBDirectStateAccess.nglTextureSubImage2D;
import static org.lwjgl.opengl.GL11.*;

/** 管理 1.20.1 的模型状态、六面纹理和供建面器读取的元数据缓存。 */
public class ModelFactory {
    public static final int MODEL_TEXTURE_SIZE = 16;
    public static final int LAYERS = Integer.numberOfTrailingZeros(MODEL_TEXTURE_SIZE);
    public static final int MODEL_MIP_LEVELS = LAYERS + 1;

    private record ModelEntry(ColourDepthTextureData down, ColourDepthTextureData up,
                              ColourDepthTextureData north, ColourDepthTextureData south,
                              ColourDepthTextureData west, ColourDepthTextureData east,
                              Block block, @Nullable BlockState biomeTintState, RenderType layer,
                              int fluidBlockStateId, int tintingColour, int flags) {
        ModelEntry(ColourDepthTextureData[] textures, Block block, BlockState biomeTintState,
                   RenderType layer, int fluidBlockStateId, int tintingColour, int flags) {
            this(textures[0], textures[1], textures[2], textures[3], textures[4], textures[5],
                    block, biomeTintState, layer, fluidBlockStateId, tintingColour, flags);
        }

        boolean sameMeshInputs(ModelEntry other) {
            return this.block == other.block && this.biomeTintState == other.biomeTintState
                    && this.layer == other.layer && this.fluidBlockStateId == other.fluidBlockStateId
                    && this.tintingColour == other.tintingColour && this.flags == other.flags
                    && this.down.sameCoverageAndDepth(other.down) && this.up.sameCoverageAndDepth(other.up)
                    && this.north.sameCoverageAndDepth(other.north) && this.south.sameCoverageAndDepth(other.south)
                    && this.west.sameCoverageAndDepth(other.west) && this.east.sameCoverageAndDepth(other.east);
        }
    }

    private final Biome DEFAULT_BIOME = Minecraft.getInstance().level.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS).value();
    private final net.minecraft.world.level.dimension.DimensionType modelDimension = Minecraft.getInstance().level.dimensionType();

    public final SoftwareModelTextureBakery bakery2;
    private final long bakeScratchBuffer = MemoryUtil.nmemAlloc(MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE*8*6);
    private final MipGen mipGen = new MipGen();


    //Model data might also contain a constant colour if the colour resolver produces a constant colour, this saves space in the
    // section buffer reverse indexing

    //model data also contains if a face should be randomly rotated,flipped etc to get rid of moire effect
    // this would be done in the fragment shader

    //The Meta-cache contains critical information needed for meshing, colour provider bit, per-face = is empty, has alpha, is solid, full width, full height
    // alpha means that some pixels have alpha values and belong in the translucent rendering layer,
    // is empty means that the face is air/shouldent be rendered as there is nothing there
    // is solid means that every pixel is fully opaque
    // full width, height, is if the blockmodel dimentions occupy a full block, e.g. comparator, some faces do some dont and some only in a specific axis

    //FIXME: the issue is e.g. leaves are translucent but the alpha value is used to colour the leaves, so a block can have alpha but still be only made up of transparent or opaque pixels
    // will need to find a way to send this info to the shader via the material, if it is in the opaque phase render as transparent with blending shiz

    //TODO: ADD an occlusion mask that can be queried (16x16 pixels takes up 4 longs) this mask shows what pixels are exactly occluded at the edge of the block
    // so that full block occlusion can work nicely


    //TODO: what might work maybe, is that all the transparent pixels should be set to the average of the other pixels
    // that way the block is always "fully occluding" (if the block model doesnt cover the entire thing), maybe
    // this has some issues with quad merging
    //TODO: ACTUALLY, full out all the transparent pixels that are _within_ the bounding box of the model
    // this will mean that when quad merging and rendering, the transparent pixels of the block where there shouldent be
    // might still work???

    // this has an issue with scaffolding i believe tho, so maybe make it a probability to render??? idk
    private final long[] metadataCache;
    private final int[] fluidStateLUT;
    private final byte[] vanillaFluidKinds;

    //Provides a map from id -> model id as multiple ids might have the same internal model id
    private final int[] idMappings;
    private final Object2IntOpenHashMap<ModelEntry> modelTexture2id = new Object2IntOpenHashMap<>();
    private final List<ModelEntry> modelEntries = new ArrayList<>();
    private final int[] modelReferences = new int[1 << 16];
    private final int[] pendingModelReferences = new int[1 << 16];
    private final BitSet sharedModelSlots = new BitSet(1 << 16);
    private final List<BlockBake> bakedStates = new ArrayList<>();
    private final int[] lastModelChange = new int[1 << 20];
    private volatile int modelRevision;
    private Runnable onModelBindingsChanged;

    private static final int MAX_RESOURCE_RESULTS = 24;
    private final AtomicInteger pendingResourceResults = new AtomicInteger();
    private final AtomicInteger requestedResourceGeneration = new AtomicInteger();
    private final ConcurrentLinkedDeque<BlockBake> retryResourceBakes = new ConcurrentLinkedDeque<>();
    private final Int2IntOpenHashMap pendingResourceBindings = new Int2IntOpenHashMap();
    private int resourceGeneration;
    private int resourceCursor;
    private int exhaustedResourceGeneration;
    private volatile boolean resourcePending;

    //Contains the set of all block ids that are currently inflight/being baked
    // this is required due to "async" nature of gpu feedback
    private final IntOpenHashSet blockStatesInFlight = new IntOpenHashSet();
    private final ReentrantLock blockStatesInFlightLock = new ReentrantLock();

    private final List<Biome> biomes = new ArrayList<>();
    private final List<Pair<Integer, BlockState>> modelsRequiringBiomeColours = new ArrayList<>();

    private static final ObjectSet<BlockState> LOGGED_SELF_CULLING_WARNING = new ObjectOpenHashSet<>();
    private static final Set<Block> LOGGED_BROKEN_COLOUR_PROVIDERS = ConcurrentHashMap.newKeySet();

    private final Mapper mapper;
    private final ModelStore storage;
    private final BiomeBlendPalette blendPalette = new BiomeBlendPalette();

    public BiomeBlendPalette blendPalette() { return this.blendPalette; }

    private final ConcurrentLinkedDeque<BlockBake> bakeQueue = new ConcurrentLinkedDeque<>();
    private static final int MAX_CONNECTED_FACE_KEYS = 4096;
    private static final int MAX_CONNECTED_MODEL_SLOTS = 2048;
    private static final int MAX_CONNECTED_UPLOADS = 24;
    private final ConcurrentHashMap<Integer, ConnectedModel> connectedModels = new ConcurrentHashMap<>();
    private final Map<ConnectedFaceKey, ConnectedFaceVariant> connectedFaces = new HashMap<>();
    private final ConcurrentLinkedDeque<ConnectedFaceVariant> connectedFaceBakes = new ConcurrentLinkedDeque<>();
    private final AtomicInteger pendingConnectedUploads = new AtomicInteger();
    private int connectedModelSlots;

    private final ConcurrentLinkedDeque<ResultUploader> uploadResults = new ConcurrentLinkedDeque<>();
    private final AtomicBoolean seasonalTintRefresh = new AtomicBoolean();
    private Runnable onTintRowsUploaded;

    private static final int SHADER_MATERIAL_OFFSET = 32;
    private final List<BlockState> uploadedModelStates = new ArrayList<>();
    private final int[] uploadedShaderMaterials = new int[1 << 16];
    private Object2IntMap<BlockState> customBlockStateIdMapping;

    //TODO: NOTE!!! is it worth even uploading as a 16x16 texture, since automatic lod selection... doing 8x8 textures might be perfectly ok!!!
    // this _quarters_ the memory requirements for the texture atlas!!! WHICH IS HUGE saving
    public ModelFactory(Mapper mapper, ModelStore storage) {
        this.mapper = mapper;
        this.storage = storage;
        this.bakery2 = new SoftwareModelTextureBakery();
        this.bakery2.setupTexture();

        this.metadataCache = new long[1<<16];
        this.fluidStateLUT = new int[1<<16];
        this.vanillaFluidKinds = new byte[1<<16];
        this.idMappings = new int[1<<20];//Max of 1 million blockstates mapping to 65k model states
        Arrays.fill(this.idMappings, -1);
        Arrays.fill(this.fluidStateLUT, -1);

        this.modelTexture2id.defaultReturnValue(-1);
        this.addEntry(0);//Add air as the first entry
    }

    public void setCustomBlockStateMapping(Object2IntMap<BlockState> mapping) {
        this.customBlockStateIdMapping = mapping;
        boolean changed = false;
        for (int modelId = 0; modelId < this.uploadedModelStates.size(); modelId++) {
            var state = this.uploadedModelStates.get(modelId);
            int material = shaderMaterial(mapping, state);
            if (material != this.uploadedShaderMaterials[modelId]) {
                long offset = (long) modelId * MODEL_SIZE + SHADER_MATERIAL_OFFSET;
                MemoryUtil.memPutInt(UploadStream.INSTANCE.upload(this.storage.modelBuffer, offset, Integer.BYTES),
                        material);
                this.uploadedShaderMaterials[modelId] = material;
                changed = true;
            }
        }
        if (changed) UploadStream.INSTANCE.commit();
    }

    private static int shaderMaterial(Object2IntMap<BlockState> mapping, BlockState state) {
        return mapping == null ? 0 : mapping.getOrDefault(state, 0);
    }

    private record BlockBake(int blockId, BlockState state, int containedFluidBlockId) {
    }

    public record ConnectedModel(BakedModel model, BlockState state, int blockId, int fluidBlockId, int generation) {}

    private record ConnectedFaceKey(ConnectedModel model, int baseModelId, int face, ConnectedTextureModel.Face geometry) {}

    public static final class ConnectedFaceVariant {
        public static final int PENDING = -1;
        public static final int BASE = -2;
        private final ConnectedFaceKey key;
        private volatile int modelId = PENDING;

        private ConnectedFaceVariant(ConnectedFaceKey key) {
            this.key = key;
        }

        public int modelId() { return this.modelId; }
    }

    public ConnectedModel connectedModel(int blockId) {
        return this.connectedModels.get(blockId);
    }

    public boolean hasConnectedModels() {
        return !this.connectedModels.isEmpty();
    }

    public Lod0ModelView createConnectedWorldView(SurfaceWorldView surface) {
        return new Lod0ModelView(surface, this.mapper, this::modelContextBiome,
                this.modelDimension.minY(), this.modelDimension.height(), this.modelDimension.hasSkyLight());
    }

    private Biome modelContextBiome(int biomeId) {
        synchronized (this.biomes) {
            return biomeId < this.biomes.size() && this.biomes.get(biomeId) != null
                    ? this.biomes.get(biomeId) : this.DEFAULT_BIOME;
        }
    }

    public ConnectedFaceVariant requestConnectedFace(ConnectedModel model, int baseModelId, int face,
                                                      ConnectedTextureModel.Face geometry) {
        if (geometry.quads().isEmpty() || model.generation != this.requestedResourceGeneration.get()) return null;
        var key = new ConnectedFaceKey(model, baseModelId, face, geometry);
        synchronized (this.connectedFaces) {
            if (model.generation != this.requestedResourceGeneration.get()) return null;
            var existing = this.connectedFaces.get(key);
            if (existing != null) return existing;
            if (this.connectedFaces.size() >= MAX_CONNECTED_FACE_KEYS) return null;
            var result = new ConnectedFaceVariant(key);
            this.connectedFaces.put(key, result);
            this.connectedFaceBakes.add(result);
            return result;
        }
    }

    private boolean processConnectedFaceBake() {
        if (this.pendingConnectedUploads.get() >= MAX_CONNECTED_UPLOADS) return false;
        var variant = this.connectedFaceBakes.poll();
        if (variant == null) return false;
        var key = variant.key;
        if (key.model.generation != this.requestedResourceGeneration.get() || key.baseModelId == 0) {
            variant.modelId = ConnectedFaceVariant.BASE;
            return true;
        }

        var base = this.modelEntries.get(key.baseModelId);
        this.bakery2.renderConnectedFace(key.geometry, key.face, this.bakeScratchBuffer);
        var pixels = readFacePixels(this.bakeScratchBuffer);
        var textures = new ColourDepthTextureData[]{base.down, base.up, base.north, base.south, base.west, base.east};
        if (pixels.equals(textures[key.face])) {
            variant.modelId = ConnectedFaceVariant.BASE;
            return true;
        }
        textures[key.face] = pixels;
        var bake = new BlockBake(key.model.blockId, key.model.state, key.model.fluidBlockId);
        synchronized (this.modelTexture2id) {
            if (key.model.generation != this.requestedResourceGeneration.get()) {
                variant.modelId = ConnectedFaceVariant.BASE;
                return true;
            }
            var upload = this.processTextureBakeResult(bake, 0, textures, (base.flags & 1) != 0,
                    (base.flags & 2) != 0, base.layer, (base.flags & 4) != 0, variant);
            if (upload != null) this.uploadResults.add(upload);
        }
        return true;
    }

    void reloadResourceAtlas() {
        this.bakery2.setupTexture();
        this.requestedResourceGeneration.incrementAndGet();
        synchronized (this.connectedFaces) {
            this.connectedFaces.clear();
            ConnectedFaceVariant obsolete;
            while ((obsolete = this.connectedFaceBakes.poll()) != null) {
                obsolete.modelId = ConnectedFaceVariant.BASE;
            }
        }
        this.resourcePending = true;
        this.requestSeasonalTintRefresh();
    }

    boolean hasPendingModelWork() {
        return this.resourcePending || !this.connectedFaceBakes.isEmpty();
    }

    public void setModelRefreshListener(Runnable listener) {
        this.onModelBindingsChanged = listener;
    }

    public int modelRevision() {
        return this.modelRevision;
    }

    public boolean hasNewerModel(int revision, int[] ids) {
        if (revision == this.modelRevision) return false;
        for (int id : ids) {
            if (this.lastModelChange[id] > revision) return true;
        }
        return false;
    }

    // ---- 模型登记与异步上传 -------------------------------------------

    public boolean addEntry(int blockId) {
        if (this.idMappings[blockId] != -1) {
            return false;
        }



        var blockState = this.mapper.getBlockStateFromBlockId(blockId);
        if (blockState.getBlock() instanceof StairBlock sb) {
            // Forge resolves supplier-backed stairs through this getter. Keep baseState
            // private so Forge's field-to-method transformer can redirect its accesses.
            blockState = sb.getModelState().getBlock().withPropertiesOf(blockState);
        }

        // Queue the contained fluid model before any block that uses it.
        int containedFluidBlockId = this.getContainedFluidBlockId(blockState);
        if (containedFluidBlockId != -1 && this.idMappings[containedFluidBlockId] == -1) {
            addEntry(containedFluidBlockId);
        }

        //We are (probably) going to be baking the block id
        // check that it is currently not inflight, if it is, return as its already being baked
        // else add it to the flight as it is going to be baked
        this.blockStatesInFlightLock.lock();
        try {
            if (this.idMappings[blockId] != -1 || !this.blockStatesInFlight.add(blockId)) {
                //Block baking is already in-flight
                return false;
            }

            VarHandle.loadLoadFence();

            //We must do this in here as otherwise there is a race condition, the order in which blocks are added to the
            // blockStatesInFlight must be the the oder they are added to the bake queue

            this.bakeQueue.add(new BlockBake(blockId, blockState, containedFluidBlockId));
            return true;

        } finally {
            this.blockStatesInFlightLock.unlock();
        }
    }

    private int getContainedFluidBlockId(BlockState state) {
        FluidState fluid = state.getFluidState();
        if (fluid.isEmpty() || state.getBlock() instanceof LiquidBlock) return -1;

        // A full occlusion cube hides its contained water in Minecraft's fluid renderer.
        if (fluid.is(FluidTags.WATER) && state.isSolidRender(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) return -1;
        return this.mapper.getIdForBlockState(fluid.createLegacyBlock());
    }

    private boolean processModelResult() {
        var bake = this.bakeQueue.poll();
        if (bake == null) return false;
        this.bakeModel(bake, 0);
        this.bakedStates.add(bake);
        return !this.bakeQueue.isEmpty();
    }

    private void bakeModel(BlockBake bake, int generation) {
        ColourDepthTextureData[] textureData = new ColourDepthTextureData[6];

        int flags = this.bakery2.renderToOutput(bake.state, this.bakeScratchBuffer);
        int connectedGeneration = this.requestedResourceGeneration.get();
        var model = Minecraft.getInstance().getBlockRenderer().getBlockModel(bake.state);
        var previousConnected = this.connectedModels.get(bake.blockId);
        boolean contextual = ConnectedTextureModel.supports(model);
        if (contextual) {
            this.connectedModels.put(bake.blockId,
                    new ConnectedModel(model, bake.state, bake.blockId, bake.containedFluidBlockId, connectedGeneration));
        } else if (previousConnected != null) {
            this.connectedModels.remove(bake.blockId);
        }


        {//Create texture data
            long ptr = this.bakeScratchBuffer;
            //long ptr = result.rawData.address;
            final int FACE_SIZE = MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE;
            for (int face = 0; face < 6; face++) {
                long faceDataPtr = ptr + (FACE_SIZE * 4) * face * 2;
                textureData[face] = readFacePixels(faceDataPtr);
            }
        }


        boolean hasDarkenedTextures = (flags&2)!=0;
        boolean isShaded = (flags&1)!=0;
        // The near renderer uses the explicit shader-pack layer even if the texture has binary alpha.
        RenderType layer = IrisUtil.forcesTranslucentTerrain(bake.state) ? RenderType.translucent() : null;
        if (layer==null && (flags&4)!=0) {
            //we do an extra check here to be sure texture is translucent

            //TODO: check this is right
            boolean anyTranslucent = false;
            for (var face : textureData) {
                anyTranslucent|=TextureUtils.hasTranslucentPixel(face);
                if (anyTranslucent) break;
            }
            if (anyTranslucent) {
                layer = RenderType.translucent();
            } else {
                boolean solid = true;
                for (var face : textureData) {
                    solid&=TextureUtils.isSolidWhereDrawn(face);
                    if (!solid) break;
                }
                if (solid) {
                    layer = RenderType.solid();
                } else {
                    layer = RenderType.cutout();
                }
            }
        }
        if (layer==null && (flags&8)!=0) {
            layer = RenderType.cutout();
        }
        if (isLeafBlockState(bake.state)) {
            layer = VoxyConfig.CONFIG.getLeafLodMode() == VoxyConfig.LeafLodMode.FAST
                    ? RenderType.solid()
                    : RenderType.cutout();
        }
        if (layer == null) {
            layer = RenderType.solid();
        }


        boolean centeredGroundCross = (flags & SoftwareModelTextureBakery.FLAG_CENTERED_GROUND_CROSS) != 0;
        synchronized (this.modelTexture2id) {
            if (generation != 0 && generation != this.requestedResourceGeneration.get()) return;
            var bakeResult = this.processTextureBakeResult(bake, generation, textureData,
                    isShaded, hasDarkenedTextures, layer, centeredGroundCross, null);
            if (bakeResult != null) this.uploadResults.add(bakeResult);
            if (generation != 0 && (contextual || previousConnected != null)) {
                this.uploadResults.add(new ConnectedResourceRefresh(bake.blockId, generation));
            }
        }
    }

    private static ColourDepthTextureData readFacePixels(long address) {
        final int samples = MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE;
        int[] colour = new int[samples];
        int[] depth = new int[samples];
        for (int i = 0; i < samples; i++) {
            long value = MemoryUtil.memGetLong(address + i * 8L);
            colour[i] = (int) value;
            depth[i] = (int) (value >>> 32);
        }
        return new ColourDepthTextureData(colour, depth, MODEL_TEXTURE_SIZE, MODEL_TEXTURE_SIZE);
    }

    private final ConcurrentLinkedDeque<Mapper.BiomeEntry> biomeQueue = new ConcurrentLinkedDeque<>();
    public void addBiome(Mapper.BiomeEntry biome) {
        this.biomeQueue.add(biome);
    }

    void requestSeasonalTintRefresh() {
        this.seasonalTintRefresh.set(true);
    }

    public void setTintRefreshListener(Runnable listener) {
        this.onTintRowsUploaded = listener;
    }

    /** 在服务线程上推进模型和生物群系队列，返回是否仍有待处理工作。 */
    public boolean processAllThings() {
        var biomeEntry = this.biomeQueue.poll();
        while (biomeEntry != null) {
            var biomeRegistry = Minecraft.getInstance().level.registryAccess().registryOrThrow(Registries.BIOME);
            var mcbiomeEntry = biomeRegistry.getOptional(ResourceLocation.tryParse(biomeEntry.biome));
            if (!mcbiomeEntry.isPresent()) {
                Logger.error("Could not find biome: " + biomeEntry.biome + " using default");
            }
            var res = this.addBiome0(biomeEntry.id, mcbiomeEntry.orElse(DEFAULT_BIOME));
            if (res != null) {
                this.uploadResults.add(res);
            }
            biomeEntry = this.biomeQueue.poll();
        }

        if (this.seasonalTintRefresh.getAndSet(false)) this.refreshBiomeTints();
        while (this.processModelResult());
        if (this.processResourceBake() || this.processConnectedFaceBake()) return true;
        return (this.blockStatesInFlight.size()!=0)||(!this.bakeQueue.isEmpty())||!this.biomeQueue.isEmpty()
                || this.seasonalTintRefresh.get();
    }

    private boolean processResourceBake() {
        int requested = this.requestedResourceGeneration.get();
        if (requested == 0 || this.pendingResourceResults.get() >= MAX_RESOURCE_RESULTS) return false;
        if (requested != this.resourceGeneration) {
            this.resourceGeneration = requested;
            this.resourceCursor = 0;
            this.pendingResourceBindings.clear();
            this.retryResourceBakes.clear();
        }
        var retry = this.retryResourceBakes.poll();
        if (retry == null && this.resourceCursor >= this.bakedStates.size()) {
            this.resourcePending = false;
            return false;
        }
        this.bakeModel(retry != null ? retry : this.bakedStates.get(this.resourceCursor++), requested);
        return true;
    }

    private void finishInitialBake(BlockBake bake, int modelId) {
        if (++this.modelReferences[modelId] > 1) this.sharedModelSlots.set(modelId);
        this.idMappings[bake.blockId] = modelId;
        this.blockStatesInFlightLock.lock();
        try {
            if (!this.blockStatesInFlight.remove(bake.blockId)) {
                throw new IllegalStateException("Model bake was not in flight for " + bake.state);
            }
        } finally {
            this.blockStatesInFlightLock.unlock();
        }
    }

    private ResourceBinding reserveResourceBinding(int blockId, int modelId, int generation) {
        this.pendingResourceBindings.put(blockId, modelId);
        this.pendingModelReferences[modelId]++;
        this.pendingResourceResults.incrementAndGet();
        return new ResourceBinding(blockId, modelId, generation);
    }

    private void publishResourceBindings(List<ResourceBinding> bindings) {
        int changed = 0;
        int revision = this.modelRevision + 1;
        synchronized (this.modelTexture2id) {
            for (var binding : bindings) {
                this.pendingModelReferences[binding.modelId]--;
                this.pendingResourceResults.decrementAndGet();
                if (binding.generation != this.requestedResourceGeneration.get()) continue;
                int previous = this.idMappings[binding.blockId];
                if (previous == binding.modelId) continue;
                this.modelReferences[previous]--;
                if (++this.modelReferences[binding.modelId] > 1) this.sharedModelSlots.set(binding.modelId);
                this.idMappings[binding.blockId] = binding.modelId;
                this.lastModelChange[binding.blockId] = revision;
                changed++;
            }
            if (changed != 0) this.modelRevision = revision;
        }
        if (changed != 0) {
            me.cortex.voxy.client.LodWorkTrace.section("resourceModelBindings", 0, changed, revision);
            if (this.onModelBindingsChanged != null) this.onModelBindingsChanged.run();
        }
    }

    private void refreshBiomeTints() {
        var previous = this.blendPalette.snapshot();
        int stride = previous.stride();
        if (stride == 0) return;
        int[] colours = previous.colours().clone();
        var changedModels = new IntArrayList();
        for (var entry : this.modelsRequiringBiomeColours) {
            int model = entry.left();
            int row = previous.rowBaseByModelId()[model];
            var provider = this.getColourProvider(entry.right().getBlock());
            if (row < 0 || provider == null) continue;
            boolean changed = false;
            for (int biomeId = 0; biomeId < stride; biomeId++) {
                var biome = this.biomes.get(biomeId);
                if (biome == null) continue;
                int tint = captureColourConstant(provider, entry.right(), biome) | 0xFF000000;
                changed |= tint != colours[row + biomeId];
                colours[row + biomeId] = tint;
            }
            if (changed) changedModels.add(model);
        }
        if (!changedModels.isEmpty()) {
            int[] models = changedModels.toIntArray();
            this.blendPalette.publishTintColours(colours, models);
            this.uploadResults.add(new TintUpload(this.blendPalette.snapshot(), models));
        }
    }

    public void drainBlendPalette() {
        if (this.blendPalette.drainUploads(this.storage.modelColourBuffer)) UploadStream.INSTANCE.commit();
    }

    private long atlasRevision;

    public long getAtlasRevision() {
        return this.atlasRevision;
    }

    public void processUploads(long totalBudgetNanos) {
        var upload = this.uploadResults.poll();
        if (upload==null) return;
        long started = System.nanoTime();
        long budget = Math.max(0L, totalBudgetNanos);
        List<ResourceBinding> bindings = null;
        List<ConnectedFacePublication> connectedPublications = null;
        List<ConnectedResourceRefresh> connectedRefreshes = null;

        glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
        glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
        glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        try {
            do {
                try {
                    if (upload instanceof ModelBakeResultUpload model) {
                        int material = shaderMaterial(this.customBlockStateIdMapping, model.state);
                        MemoryUtil.memPutInt(model.model.address + SHADER_MATERIAL_OFFSET, material);
                        this.uploadedShaderMaterials[model.modelId] = material;
                        this.uploadedModelStates.add(model.modelId, model.state);
                    }
                    upload.upload(this.storage);
                    if (upload instanceof ModelBakeResultUpload) this.atlasRevision++;
                    var binding = upload instanceof ModelBakeResultUpload model ? model.binding
                            : upload instanceof ResourceBinding result ? result : null;
                    if (binding != null) {
                        if (bindings == null) bindings = new ArrayList<>();
                        bindings.add(binding);
                    }
                    if (upload instanceof ConnectedFacePublication publication) {
                        if (connectedPublications == null) connectedPublications = new ArrayList<>();
                        connectedPublications.add(publication);
                    }
                    if (upload instanceof ConnectedResourceRefresh refresh) {
                        if (connectedRefreshes == null) connectedRefreshes = new ArrayList<>();
                        connectedRefreshes.add(refresh);
                    }
                    if (upload instanceof TintUpload && this.onTintRowsUploaded != null) {
                        this.onTintRowsUploaded.run();
                    }
                } finally {
                    upload.free();
                }
                // 预算耗尽后不再出队，剩余结果留待下一帧处理。
            } while (System.nanoTime() - started < budget
                    && (upload = this.uploadResults.poll()) != null);
        } finally {
            UploadStream.INSTANCE.commit();
            if (bindings != null) this.publishResourceBindings(bindings);
            if (connectedPublications != null) {
                for (var publication : connectedPublications) {
                    publication.variant.modelId = publication.variant.key.model.generation == this.requestedResourceGeneration.get()
                            ? publication.modelId : ConnectedFaceVariant.BASE;
                    this.pendingConnectedUploads.decrementAndGet();
                }
            }
            if (connectedRefreshes != null) this.publishConnectedRefreshes(connectedRefreshes);
        }
    }

    private void publishConnectedRefreshes(List<ConnectedResourceRefresh> refreshes) {
        int revision = this.modelRevision + 1;
        boolean changed = false;
        for (var refresh : refreshes) {
            if (refresh.generation != this.requestedResourceGeneration.get()) continue;
            this.lastModelChange[refresh.blockId] = revision;
            changed = true;
        }
        if (changed) {
            this.modelRevision = revision;
            if (this.onModelBindingsChanged != null) this.onModelBindingsChanged.run();
        }
    }

    private record ConnectedFacePublication(ConnectedFaceVariant variant, int modelId) implements ResultUploader {
        @Override public void upload(ModelStore store) {}
        @Override public void free() {}
    }

    private record ConnectedResourceRefresh(int blockId, int generation) implements ResultUploader {
        @Override public void upload(ModelStore store) {}
        @Override public void free() {}
    }

    private interface ResultUploader {
        void upload(ModelStore store);
        void free();
    }

    private record ResourceBinding(int blockId, int modelId, int generation) implements ResultUploader {
        @Override public void upload(ModelStore store) {}
        @Override public void free() {}
    }

    private final class TextureUpdate implements ResultUploader {
        private final MemoryBuffer pixels = new MemoryBuffer((6L * computeSizeWithMips(MODEL_TEXTURE_SIZE)) * 4);
        private final BlockBake bake;
        private final int generation;
        private final int slot;
        private final ModelEntry previous;
        private final ModelEntry next;

        TextureUpdate(BlockBake bake, int generation, int slot, ModelEntry previous, ModelEntry next) {
            this.bake = bake;
            this.generation = generation;
            this.slot = slot;
            this.previous = previous;
            this.next = next;
        }

        @Override
        public void upload(ModelStore store) {
            try {
                synchronized (ModelFactory.this.modelTexture2id) {
                    if (this.generation != ModelFactory.this.requestedResourceGeneration.get()) return;
                    if (ModelFactory.this.modelReferences[this.slot] != 1 || ModelFactory.this.sharedModelSlots.get(this.slot)
                            || ModelFactory.this.pendingModelReferences[this.slot] != 0
                            || ModelFactory.this.modelEntries.get(this.slot) != this.previous
                            || ModelFactory.this.idMappings[this.bake.blockId] != this.slot
                            || ModelFactory.this.modelTexture2id.containsKey(this.next)) {
                        ModelFactory.this.retryResourceBakes.add(this.bake);
                        ModelFactory.this.resourcePending = true;
                        return;
                    }
                    uploadTexture(store.textures, this.slot, this.pixels);
                    ModelFactory.this.modelTexture2id.removeInt(this.previous);
                    ModelFactory.this.modelTexture2id.put(this.next, this.slot);
                    ModelFactory.this.modelEntries.set(this.slot, this.next);
                    ModelFactory.this.atlasRevision++;
                    me.cortex.voxy.client.LodWorkTrace.section("resourceTextureUpdated", 0, 1, this.slot);
                }
            } finally {
                ModelFactory.this.pendingResourceResults.decrementAndGet();
            }
        }

        @Override
        public void free() {
            this.pixels.free();
        }
    }

    private static void uploadTexture(GlTexture atlas, int modelId, MemoryBuffer texture) {
        int x = (modelId & 0xFF) * MODEL_TEXTURE_SIZE * 3;
        int y = ((modelId >> 8) & 0xFF) * MODEL_TEXTURE_SIZE * 2;
        long address = texture.address;
        for (int lvl = 0; lvl < MODEL_MIP_LEVELS; lvl++) {
            nglTextureSubImage2D(atlas.id, lvl, x >> lvl, y >> lvl, (MODEL_TEXTURE_SIZE * 3) >> lvl,
                    (MODEL_TEXTURE_SIZE * 2) >> lvl, GL_RGBA, GL_UNSIGNED_BYTE, address);
            address += (MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE * 3 * 2 * 4) >> (lvl << 1);
        }
    }

    private record TintUpload(BiomeBlendPalette.Snapshot colours, int[] changedModels) implements ResultUploader {
        @Override
        public void upload(ModelStore store) {
            for (int model : this.changedModels) {
                int row = this.colours.rowBaseByModelId()[model];
                int count = this.colours.stride();
                long offset = (BiomeBlendPalette.NORMAL_COLOUR_BASE + row) * 4L;
                long dst = UploadStream.INSTANCE.upload(store.modelColourBuffer, offset, count * 4L);
                MemoryUtil.memIntBuffer(dst, count).put(this.colours.colours(), row, count);
            }
            me.cortex.voxy.client.LodWorkTrace.section("seasonTintRowsUploaded", 0, this.changedModels.length,
                    this.colours.tintRevision());
        }

        @Override
        public void free() {}
    }

    private static final class ModelBakeResultUpload implements ResultUploader {
        private final MemoryBuffer model = new MemoryBuffer(MODEL_SIZE).zero();
        private final MemoryBuffer texture = new MemoryBuffer((2L*3*computeSizeWithMips(MODEL_TEXTURE_SIZE))*4);

        public int modelId = -1;
        private BlockState state;
        private ResourceBinding binding;

        public int biomeUploadIndex = -1;
        public @Nullable MemoryBuffer biomeUpload;

        public void upload(ModelStore store) {//Uploads and resets for reuse
            if (this.biomeUploadIndex != -1) {
                store.ensureBiomeColourCapacity(this.biomeUploadIndex + this.biomeUpload.size / 4);
            }
            this.upload(store.modelBuffer, store.modelColourBuffer, store.textures);
        }

        public void upload(GlBuffer modelBuffer, GlBuffer colourBuffer, GlTexture atlas) {//Uploads and resets for reuse
            this.model.cpyTo(UploadStream.INSTANCE.upload(modelBuffer, (long) this.modelId * MODEL_SIZE, MODEL_SIZE));
            if (this.biomeUploadIndex != -1) {
                this.biomeUpload.cpyTo(UploadStream.INSTANCE.upload(colourBuffer, (BiomeBlendPalette.NORMAL_COLOUR_BASE + this.biomeUploadIndex) * 4L, this.biomeUpload.size));
                this.biomeUploadIndex = -1;
                this.biomeUpload.free();
                this.biomeUpload = null;
            }

            uploadTexture(atlas, this.modelId, this.texture);

            this.modelId = -1;
        }

        public void free() {
            this.model.free();
            this.texture.free();
            if (this.biomeUpload != null) {
                this.biomeUpload.free();
            }
        }
    }

    // ---- 纹理元数据与染色 ---------------------------------------------

    private ResultUploader processTextureBakeResult(BlockBake bake, int generation,
                                                            ColourDepthTextureData[] textureData,
                                                            boolean isShaded, boolean darkenedTinting,
                                                            RenderType layer, boolean centeredGroundCross,
                                                            ConnectedFaceVariant connected) {
        int blockId = bake.blockId;
        BlockState blockState = bake.state;
        int previousModelId = this.idMappings[blockId];

        //TODO: add thing for `blockState.hasEmissiveLighting()` and `blockState.getLuminance()`

        boolean isFluid = blockState.getBlock() instanceof LiquidBlock;
        byte vanillaFluidKind = !isFluid ? 0
                : blockState.getFluidState().is(FluidTags.WATER) ? (byte) 1
                : blockState.getFluidState().is(FluidTags.LAVA) ? (byte) 2
                : 0;
        boolean leafModel = isLeafBlockState(blockState);
        boolean balancedLeaf = leafModel
                && VoxyConfig.CONFIG.getLeafLodMode() == VoxyConfig.LeafLodMode.BALANCED;
        boolean cullBackfaces = layer == RenderType.translucent() && blockState.getBlock() instanceof IceBlock;
        boolean trackModel = me.cortex.voxy.client.compat.distant.TrackLodReplacement.isTrack(blockState);
        int modelId = -1;


        int clientFluidStateId = -1;

        if (bake.containedFluidBlockId != -1) {
            int current = this.idMappings[bake.containedFluidBlockId];
            clientFluidStateId = generation == 0 ? current
                    : this.pendingResourceBindings.getOrDefault(bake.containedFluidBlockId, current);
            if (clientFluidStateId == -1) {
                throw new IllegalStateException("Block has a fluid state but fluid state is not already baked!!!");
            }
        }

        var colourProvider = getColourProvider(blockState.getBlock());

        boolean isBiomeColourDependent = false;
        int constantTint = -1;
        if (colourProvider != null) {
            try {
                isBiomeColourDependent = isBiomeDependentColour(colourProvider, blockState);
                if (!isBiomeColourDependent) {
                    constantTint = captureColourConstant(colourProvider, blockState, DEFAULT_BIOME) | 0xFF000000;
                }
            } catch (RuntimeException e) {
                // Some third-party color providers only support real worlds or
                // particular block states. Their failure must not abort all LODs.
                if (LOGGED_BROKEN_COLOUR_PROVIDERS.add(blockState.getBlock())) {
                    Logger.warn("Ignoring broken block color provider for", BuiltInRegistries.BLOCK.getKey(blockState.getBlock()), e);
                }
                colourProvider = null;
                isBiomeColourDependent = false;
            }
        }

        if (clientFluidStateId != -1) {
            isBiomeColourDependent |= ModelQueries.isBiomeColoured(this.getModelMetadataFromClientId(clientFluidStateId));
        }
        int flags = (isShaded ? 1 : 0) | (darkenedTinting ? 2 : 0) | (centeredGroundCross ? 4 : 0)
                | (balancedLeaf ? 8 : 0) | (trackModel ? 16 : 0) | (cullBackfaces ? 32 : 0)
                | (colourProvider != null ? 64 : 0) | (Byte.toUnsignedInt(vanillaFluidKind) << 7)
                | (isFluid ? Math.round(blockState.getFluidState().getOwnHeight() * 9.0f) << 9 : 0);
        var entry = new ModelEntry(textureData, blockState.getBlock(), isBiomeColourDependent || connected != null ? blockState : null,
                layer, clientFluidStateId, constantTint, flags);
        int duplicate = this.modelTexture2id.getInt(entry);
        if (duplicate != -1) {
            if (connected != null) {
                this.pendingConnectedUploads.incrementAndGet();
                return new ConnectedFacePublication(connected, duplicate);
            } else if (generation == 0) {
                this.finishInitialBake(bake, duplicate);
            } else if (duplicate != previousModelId) {
                return this.reserveResourceBinding(blockId, duplicate, generation);
            }
            return null;
        }
        if (generation != 0 && this.modelReferences[previousModelId] == 1 && !this.sharedModelSlots.get(previousModelId)
                && this.pendingModelReferences[previousModelId] == 0) {
            var previous = this.modelEntries.get(previousModelId);
            if (previous.sameMeshInputs(entry)) {
                var update = new TextureUpdate(bake, generation, previousModelId, previous, entry);
                this.mipGen.putTextures(darkenedTinting, textureData, update.pixels);
                this.pendingResourceResults.incrementAndGet();
                return update;
            }
        }

        // Incompatible models occupy a separate slot. Cached and published
        // meshes retain the exact model they were built against.
        modelId = this.modelEntries.size();
        if (connected != null && (this.connectedModelSlots >= MAX_CONNECTED_MODEL_SLOTS
                || modelId >= this.modelReferences.length - MAX_CONNECTED_MODEL_SLOTS)) {
            connected.modelId = ConnectedFaceVariant.BASE;
            return null;
        }
        if (modelId >= this.modelReferences.length) {
            if (generation != 0) {
                if (this.exhaustedResourceGeneration != generation) {
                    this.exhaustedResourceGeneration = generation;
                    Logger.warn("Voxy's model atlas is full. Some resource changes will take effect after rejoining");
                }
                return null;
            }
            throw new IllegalStateException("Voxy model atlas is full");
        }
        this.modelEntries.add(entry);
        this.modelTexture2id.put(entry, modelId);

        if (isFluid) {
            this.fluidStateLUT[modelId] = modelId;
            this.vanillaFluidKinds[modelId] = vanillaFluidKind;
        } else if (clientFluidStateId != -1) {
            this.fluidStateLUT[modelId] = clientFluidStateId;
        }


        int checkMode = layer==RenderType.solid()?TextureUtils.WRITE_CHECK_STENCIL:TextureUtils.WRITE_CHECK_ALPHA;




        ModelBakeResultUpload uploadResult = new ModelBakeResultUpload();
        uploadResult.modelId = modelId;
        uploadResult.state = blockState;
        long uploadPtr = uploadResult.model.address;

        //TODO: implement;
        // TODO: if it has a constant colour instead... idk why (apparently for things like spruce leaves)?? but premultiply the texture data by the constant colour


        //TODO: special case stuff like vines and glow lichen, where it can be represented by a single double sided quad
        // since that would help alot with perf of lots of vines, can be done by having one of the faces just not exist and the other be in no occlusion mode

        var depths = computeModelDepth(textureData, checkMode, layer!=RenderType.solid()?TextureUtils.DEPTH_MODE_MIN:TextureUtils.DEPTH_MODE_AVG);
        if (centeredGroundCross) {
            for (int face = 2; face < 6; face++) {
                if (depths[face] > -0.1f) depths[face] = 0.5f;
            }
        }

        //TODO: THIS, note this can be tested for in 2 ways, re render the model with quad culling disabled and see if the result
        // is the same, (if yes then needs double sided quads)
        // another way to test it is if e.g. up and down havent got anything rendered but the sides do (e.g. all plants etc)
        boolean needsDoubleSidedQuads = (depths[0] < -0.1 && depths[1] < -0.1) || (depths[2] < -0.1 && depths[3] < -0.1) || (depths[4] < -0.1 && depths[5] < -0.1);


        boolean cullsSame = false;

        {
            //TODO: Could also move this into the RenderDataFactory and do it on the actual blockstates instead of a guestimation
            boolean allTrue = true;
            boolean allFalse = true;
            //Guestimation test for if the block culls itself
            for (var dir : Direction.values()) {
                if (blockState.skipRendering(blockState, dir)) {
                    allFalse = false;
                } else {
                    allTrue = false;
                }
            }

            if (allFalse == allTrue) {//If only some sides where self culled then abort
                cullsSame = false;
                //if (LOGGED_SELF_CULLING_WARNING.add(blockState))
                //    Logger.info("Warning! blockstate: " + blockState + " only culled against its self some of the time");
            }

            if (allTrue) {
                cullsSame = true;
            }
        }
        if (balancedLeaf) {
            cullsSame = true;
        }


        //Each face gets 1 byte, with the top 2 bytes being for whatever
        long metadata = 0;
        metadata |= isBiomeColourDependent?1:0;
        metadata |= layer == RenderType.translucent()?2:0;
        metadata |= needsDoubleSidedQuads?4:0;
        metadata |= clientFluidStateId != -1 ? 8 : 0;//Has a renderable contained fluid
        metadata |= isFluid?16:0;//Is a fluid

        metadata |= cullsSame?32:0;

        boolean fullyOpaque = true;

        //TODO: FIXME faces that have the same "alignment depth" e.g. (sizes[0]+sizes[1])~=1 can be merged into a double faced single quad

        //TODO: add a bunch of control config options for overriding/setting options of metadata for each face of each type
        for (int face = 5; face != -1; face--) {//In reverse order to make indexing into the metadata long easier
            long faceUploadPtr = uploadPtr + 4L * face;//Each face gets 4 bytes worth of data
            metadata <<= 8;
            float offset = depths[face];
            if (offset < -0.1) {//Face is empty, so ignore
                metadata |= 0xFF;//Mark the face as non-existent
                //Set to -1 as safepoint
                MemoryUtil.memPutInt(faceUploadPtr, -1);

                fullyOpaque = false;
                continue;
            }
            var faceSize = TextureUtils.computeBounds(textureData[face], checkMode);
            int writeCount = TextureUtils.getWrittenPixelCount(textureData[face], checkMode);

            boolean faceCoversFullBlock = faceSize[0] == 0 && faceSize[2] == 0 &&
                    faceSize[1] == (MODEL_TEXTURE_SIZE-1) && faceSize[3] == (MODEL_TEXTURE_SIZE-1);

            //TODO: use faceSize and the depths to compute if mesh can be correctly rendered

            metadata |= faceCoversFullBlock?2:0;

            //TODO: add alot of config options for the following
            boolean occludesFace = true;
            occludesFace &= layer != RenderType.translucent();//If its translucent, it doesnt occlude

            //TODO: make this an option, basicly if the face is really close, it occludes otherwise it doesnt
            occludesFace &= offset < 0.1;//If the face is rendered far away from the other face, then it doesnt occlude

            if (occludesFace) {
                occludesFace &= ((float)writeCount)/(MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE) > 0.9;// only occlude if the face covers more than 90% of the face
            }
            occludesFace &= faceCoversFullBlock;
            metadata |= occludesFace?1:0;
            fullyOpaque &= occludesFace;



            boolean canBeOccluded = true;
            //TODO: make this an option on how far/close
            canBeOccluded &= offset < 0.3;//If the face is rendered far away from the other face, then it cant be occluded

            metadata |= canBeOccluded?4:0;

            //Face uses its own lighting if its not flat against the adjacent block & isnt traslucent
            metadata |= (offset > 0.01 || layer == RenderType.translucent())?0b1000:0;



            if (MODEL_TEXTURE_SIZE-1 != 15) {
                //Scale face size from 0->this.modelTextureSize-1 to 0->15
                for (int i = 0; i < 4; i++) {
                    faceSize[i] = Math.round((((float) faceSize[i]) / (MODEL_TEXTURE_SIZE - 1)) * 15);
                }
            }

            int faceModelData = 0;
            faceModelData |= faceSize[0] | (faceSize[1]<<4) | (faceSize[2]<<8) | (faceSize[3]<<12);
            //Change the scale from 0->1 (ends inclusive)
            // this is cursed also warning stuff at 63 (i.e half a pixel from the end will be clamped to the end)
            int enc = Math.round(offset*64);
            faceModelData |= Math.min(enc,62)<<16;
            //Still have 11 bits free

            //Stuff like fences are solid, however they have extra side piece that mean it needs to have discard on
            int area = (faceSize[1]-faceSize[0]+1) * (faceSize[3]-faceSize[2]+1);
            boolean needsAlphaDiscard = ((float)writeCount)/area<0.9;//If the amount of area covered by written pixels is less than a threashold, disable discard as its not needed

            needsAlphaDiscard |= layer != RenderType.solid();
            needsAlphaDiscard &= layer != RenderType.translucent();//Translucent doesnt have alpha discard
            faceModelData |= needsAlphaDiscard?1<<22:0;

            faceModelData |= ((!faceCoversFullBlock)&&layer != RenderType.translucent())?1<<23:0;//Alpha discard override, translucency doesnt have alpha discard

            //Bits 24,25 are tint metadata
            if (colourProvider!=null) {//We have a colour provider
                int tintState = leafModel ? 3 : TextureUtils.computeFaceTint(textureData[face], checkMode);
                if (tintState == 2) {//Partial tint
                    faceModelData |= 1<<24;
                } else if (tintState == 3) {//Full tint
                    faceModelData |= 2<<24;
                }
            }

            MemoryUtil.memPutInt(faceUploadPtr, faceModelData);
        }

        metadata |= fullyOpaque?(1L<<(48+6)):0;

        boolean canBeCorrectlyRendered = true;//This represents if a model can be correctly (perfectly) represented
        // i.e. no gaps

        //block emission
        metadata |= ((long)getBlockLightEmission(blockState))<<(48+7);
        FluidState fluidState = blockState.getFluidState();
        int fluidHeight = isFluid
                ? Math.max(1, Math.min(9, Math.round(fluidState.getOwnHeight() * 9.0f)))
                : 0;
        metadata |= ((long) fluidHeight) << 59;

        this.metadataCache[modelId] = metadata;

        uploadPtr += 4*6;
        //Have 40 bytes free for remaining model data
        // todo: put in like the render layer type ig? along with colour resolver info
        int modelFlags = 0;
        modelFlags |= colourProvider != null?1:0;
        modelFlags |= isBiomeColourDependent?2:0;//Basicly whether to use the next int as a colour or as a base index/id into a colour buffer for biome dependent colours
        modelFlags |= layer == RenderType.translucent()?4:0;//Is translucent


        //TODO: THIS
        modelFlags |= isShaded?8:0;//model has AO and shade
        modelFlags |= isFluid && blockState.getFluidState().is(FluidTags.WATER) ? 16 : 0;
        modelFlags |= balancedLeaf ? 32 : 0;
        modelFlags |= isFluid && blockState.getFluidState().is(FluidTags.LAVA) ? 64 : 0;
        modelFlags |= leafModel ? 128 : 0;
        modelFlags |= fluidHeight << 8;
        modelFlags |= isFluid ? (1 << 12) : 0;
        modelFlags |= trackModel ? (1 << 13) : 0;
        modelFlags |= cullBackfaces ? (1 << 14) : 0;

        //modelFlags |= blockRenderLayer == RenderLayer.getSolid()?0:1;// should discard alpha
        MemoryUtil.memPutInt(uploadPtr, modelFlags); uploadPtr += 4;


        //Temporary override to always be non biome specific
        if (colourProvider == null) {
            MemoryUtil.memPutInt(uploadPtr, -1);//Set the default to nothing so that its faster on the gpu
        } else if (!isBiomeColourDependent) {
            MemoryUtil.memPutInt(uploadPtr, entry.tintingColour);
        } else {
            //Populate the list of biomes for the model state
            int biomeIndex = this.modelsRequiringBiomeColours.size() * this.biomes.size();
            MemoryUtil.memPutInt(uploadPtr, biomeIndex);
            this.modelsRequiringBiomeColours.add(new Pair<>(modelId, blockState));
            if (!this.biomes.isEmpty()) {
                uploadResult.biomeUploadIndex = biomeIndex;
                long clrUploadPtr = (uploadResult.biomeUpload = new MemoryBuffer(4L * this.biomes.size())).address;
                for (var biome : this.biomes) {
                    MemoryUtil.memPutInt(clrUploadPtr, biome == null ? 0
                            : captureColourConstant(colourProvider, blockState, biome) | 0xFF000000);
                    clrUploadPtr += 4;
                }
                long rowAddress = uploadResult.biomeUpload.address;
                this.blendPalette.mirrorRow(modelId, biomeIndex,
                        index -> MemoryUtil.memGetInt(rowAddress + index * 4L), this.biomes.size());
            }
        }
        uploadPtr += 4;

        //have 32 bytes of free space after here

        // The render thread writes the active shader's material ID at upload time.
        uploadPtr += 4;


        //Note: if the layer isSolid then need to fill all the points in the texture where alpha == 0 with the average colour
        // of the surrounding blocks but only within the computed face size bounds

        //TODO callback to inject extra data into the model data


        this.mipGen.putTextures(darkenedTinting, textureData, uploadResult.texture);

        //glGenerateTextureMipmap(this.textures.id);

        //Set the mapping at the very end
        if (connected != null) {
            this.connectedModelSlots++;
            this.pendingConnectedUploads.incrementAndGet();
            this.uploadResults.add(uploadResult);
            return new ConnectedFacePublication(connected, modelId);
        } else if (generation == 0) {
            this.finishInitialBake(bake, modelId);
        } else {
            uploadResult.binding = this.reserveResourceBinding(blockId, modelId, generation);
        }

        return uploadResult;
    }

    private static int getBlockLightEmission(BlockState state) {
        boolean isEmissive = state.emissiveRendering(new BlockGetter() {
            @Override
            public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return state.getFluidState();
            }

            @Override
            public int getHeight() {
                return 0;
            }

            @Override
            public int getMinBuildHeight() {
                return 0;
            }
        }, BlockPos.ZERO);
        if (isEmissive) {
            return 15;//full bright
        }
        return Math.max(0, Math.min(15, state.getLightEmission()));
    }

    private static final class BiomeUploadResult implements ResultUploader {
        private final MemoryBuffer biomeColourBuffer;
        private final MemoryBuffer modelBiomeIndexPairs;
        private BiomeUploadResult(int biomes, int models) {
            this.biomeColourBuffer = new MemoryBuffer(biomes*models*4);
            this.modelBiomeIndexPairs = new MemoryBuffer(models*8);
        }

        public void upload(ModelStore store) {
            store.ensureBiomeColourCapacity(this.biomeColourBuffer.size / 4);
            this.upload(store.modelBuffer, store.modelColourBuffer);
        }

        public void upload(GlBuffer modelBuffer, GlBuffer modelColourBuffer) {
            this.biomeColourBuffer.cpyTo(UploadStream.INSTANCE.upload(modelColourBuffer, BiomeBlendPalette.NORMAL_COLOUR_BASE * 4L, this.biomeColourBuffer.size));

            //TODO: optimize this to like a compute scatter update or something
            long ptr = this.modelBiomeIndexPairs.address;
            for (long offset = 0; offset < this.modelBiomeIndexPairs.size; offset += 8) {
                long v = MemoryUtil.memGetLong(ptr);ptr += 8;
                MemoryUtil.memPutInt(UploadStream.INSTANCE.upload(modelBuffer, (MODEL_SIZE*(v&((1L<<32)-1)))+ 4*6 + 4, 4), (int) (v>>>32));
            }

            this.biomeColourBuffer.free();
            this.modelBiomeIndexPairs.free();
        }

        public void free() {
            if (!this.biomeColourBuffer.isFreed()) {
                this.biomeColourBuffer.free();
                this.modelBiomeIndexPairs.free();
            }
        }
    }

    private BiomeUploadResult addBiome0(int id, Biome biome) {
        if (biome == null) {
            throw new IllegalStateException("Null biome");
        }
        Biome oldBiome;
        synchronized (this.biomes) {
            for (int i = this.biomes.size(); i <= id; i++) {
                this.biomes.add(null);
            }
            oldBiome = this.biomes.set(id, biome);
        }

        if (oldBiome != null && oldBiome != biome) {
            throw new IllegalStateException("Biome was put in an id that was not null");
        }
        if (oldBiome == biome) {
            Logger.error("Biome added was a duplicate: " + id);
            return null;
        }

        if (this.modelsRequiringBiomeColours.isEmpty()) return null;

        var result = new BiomeUploadResult(this.biomes.size(), this.modelsRequiringBiomeColours.size());

        int i = 0;
        long modelUpPtr = result.modelBiomeIndexPairs.address;
        for (var entry : this.modelsRequiringBiomeColours) {
            var colourProvider = getColourProvider(entry.right().getBlock());
            if (colourProvider == null) {
                throw new IllegalStateException();
            }
            //Populate the list of biomes for the model state
            int biomeIndex = (i++) * this.biomes.size();
            MemoryUtil.memPutLong(modelUpPtr, Integer.toUnsignedLong(entry.left())|(Integer.toUnsignedLong(biomeIndex)<<32));modelUpPtr+=8;
            long clrUploadPtr = result.biomeColourBuffer.address + biomeIndex * 4L;
            for (var biomeE : this.biomes) {
                MemoryUtil.memPutInt(clrUploadPtr, biomeE == null ? 0
                        : captureColourConstant(colourProvider, entry.right(), biomeE) | 0xFF000000);
                clrUploadPtr += 4;
            }
        }

        this.blendPalette.mirrorRebuild(result.modelBiomeIndexPairs.address,
                this.modelsRequiringBiomeColours.size(), result.biomeColourBuffer.address,
                (int)(result.biomeColourBuffer.size / 4), this.biomes.size());
        return result;
    }

    private BlockColor getColourProvider(Block block) {
        BlockState state = block.defaultBlockState();
        var colors = Minecraft.getInstance().getBlockColors();
        BlockColor provider = colors::getColor;
        int colour;
        try {
            colour = captureColourConstant(provider, state, DEFAULT_BIOME);
        } catch (Exception ignored) {
            return null;
        }
        // In 1.20.1, leaves use -1 for a missing provider; fluids still need the existing path.
        if (colour == 0 || (isLeafBlockState(state) && colour == -1)) {
            return null;
        }
        return provider;
    }

    //TODO: add a method to detect biome dependent colours (can do by detecting if getColor is ever called)
    // if it is, need to add it to a list and mark it as biome colour dependent or something then the shader
    // will either use the uint as an index or a direct colour multiplier
    private static int captureColourConstant(BlockColor colorProvider, BlockState state, Biome biome) {
        var getter = new BlockAndTintGetter() {

            @Override
            public int getBrightness(LightLayer type, BlockPos pos) {
                return 0;
            }

            @Override
            public LevelLightEngine getLightEngine() {
                return null;
            }

            @Override
            public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
                return colorResolver.getColor(biome, 0, 0);
            }

            @Nullable
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return state.getFluidState();
            }

            @Override
            public int getHeight() {
                return 0;
            }

            @Override
            public int getMinBuildHeight() {
                return 0;
            }

            @Override
            public float getShade(Direction direction, boolean bl) {
                return Minecraft.getInstance().level.getShade(direction, bl);
            }
        };
        // TFC grass colors are climate-dependent and ignore this synthetic getter.
        // Sampling the world origin during an asynchronous model bake can return
        // black when the client level is unavailable. TFC supplies a stable
        // default grass color when the position is null (also used for items).
        BlockPos samplePos = isTfcGrass(state) ? null : BlockPos.ZERO;
        int c = colorProvider.getColor(state, getter, samplePos, 0);
        if (c!=-1) return c;
        return colorProvider.getColor(state, getter, samplePos, 1);
    }

    private static boolean isTfcGrass(BlockState state) {
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (!"tfc".equals(id.getNamespace())) return false;
        String path = id.getPath();
        return path.startsWith("grass/") || path.startsWith("clay_grass/")
                || path.equals("peat_grass") || path.equals("kaolin_clay_grass");
    }

    public static boolean isLeafBlockState(BlockState state) {
        return state.is(BlockTags.LEAVES) || state.getBlock() instanceof LeavesBlock;
    }

    private static boolean isBiomeDependentColour(BlockColor colorProvider, BlockState state) {
        boolean[] biomeDependent = new boolean[1];
        var getter = new BlockAndTintGetter() {
            @Override
            public float getShade(Direction direction, boolean shaded) {
                return 0;
            }

            @Override
            public int getBrightness(LightLayer type, BlockPos pos) {
                return 0;
            }

            @Override
            public LevelLightEngine getLightEngine() {
                return null;
            }

            @Override
            public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
                biomeDependent[0] = true;
                return 0;
            }

            @Nullable
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return state.getFluidState();
            }

            @Override
            public int getHeight() {
                return 0;
            }

            @Override
            public int getMinBuildHeight() {
                return 0;
            }
        };
        colorProvider.getColor(state, getter, BlockPos.ZERO, 0);
        colorProvider.getColor(state, getter, BlockPos.ZERO, 1);
        return biomeDependent[0];
    }

    private static float[] computeModelDepth(ColourDepthTextureData[] textures, int checkMode) {
        return computeModelDepth(textures, checkMode, TextureUtils.DEPTH_MODE_AVG);
    }

    private static float[] computeModelDepth(ColourDepthTextureData[] textures, int checkMode, int computeMode) {
        float[] res = new float[6];
        for (var dir : Direction.values()) {
            var data = textures[dir.get3DDataValue()];
            float fd = TextureUtils.computeDepth(data, computeMode, checkMode);//Compute the min float depth, smaller means closer to the camera, range 0-1
            //int depth = Math.round(fd * MODEL_TEXTURE_SIZE);
            //If fd is -1, it means that there was nothing rendered on that face and it should be discarded
            if (fd < -0.1) {
                res[dir.ordinal()] = -1;
            } else {
                res[dir.ordinal()] = fd;//((float) depth)/MODEL_TEXTURE_SIZE;
            }
        }
        return res;
    }

    // ---- 渲染热路径查询与资源释放 -------------------------------------

    public int[] _unsafeRawAccess() {
        return this.idMappings;
    }

    public int getModelId(int blockId) {
        int map = this.idMappings[blockId];
        if (map == -1) {
            throw new IdNotYetComputedException(blockId, true);
        }
        return map;
    }

    public boolean hasModelForBlockId(int blockId) {
        return this.idMappings[blockId] != -1;
    }

    public boolean hasFluidStateForClientId(int clientBlockStateId) {
        return this.fluidStateLUT[clientBlockStateId] != -1;
    }

    public int getFluidClientStateId(int clientBlockStateId) {
        int map = this.fluidStateLUT[clientBlockStateId];
        if (map == -1) {
            throw new IdNotYetComputedException(clientBlockStateId, false);
        }
        return map;
    }

    public int getVanillaFluidKind(int clientId) {
        return this.vanillaFluidKinds[clientId];
    }

    public final long getModelMetadataFromClientId(int clientId) {
        return this.metadataCache[clientId];
    }


    public void free() {
        this.bakery2.free();
        MemoryUtil.nmemFree(this.bakeScratchBuffer);
        while (!this.uploadResults.isEmpty()) {
            this.uploadResults.poll().free();
        }
    }

    public int getBakedCount() {
        return this.modelTexture2id.size();
    }

    public int getInflightCount() {
        //TODO replace all of this with an atomic?
        int size = this.blockStatesInFlight.size();
        size += this.uploadResults.size();
        size += this.biomeQueue.size();
        size += this.bakeQueue.size();
        size += this.connectedFaceBakes.size();
        return size;
    }


    private static int computeSizeWithMips(int size) {
        int total = 0;
        for (;size!=0;size>>=1) total += size*size;
        return total;
    }
}
