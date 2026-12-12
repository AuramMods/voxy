package me.cortex.voxy.client.mixin.sodium;

import me.cortex.voxy.client.ICheekyClientChunkCache;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.jellysquid.mods.sodium.client.gl.device.CommandList;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSectionManager;
import me.jellysquid.mods.sodium.client.render.chunk.compile.executor.ChunkBuilder;
import me.jellysquid.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import me.jellysquid.mods.sodium.client.render.chunk.map.ChunkTrackerHolder;
import me.jellysquid.mods.sodium.client.render.chunk.occlusion.OcclusionCuller;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
//? if 1.21.1
//import me.jellysquid.mods.sodium.client.render.chunk.translucent_sorting.SortBehavior;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;

@Mixin(value = RenderSectionManager.class, remap = false)
public class MixinRenderSectionManager {
    @Shadow(aliases = "world") @Final private ClientLevel level;

    @Shadow @Final private ChunkBuilder builder;

    // Keep the main view's selection for as long as Embeddium reuses its render list.
    @Unique private final ArrayList<RenderSection> voxy$visibleBuiltSections = new ArrayList<>();

    @Inject(method = "resetRenderLists", at = @At("HEAD"))
    private void voxy$clearVisibleSections(CallbackInfo ci) {
        if (!IrisUtil.irisShadowActive()) this.voxy$visibleBuiltSections.clear();
    }

    // Cubism's visibility redirect can add the culler receiver before the visitor.
    @ModifyArg(method = "createTerrainRenderList", at = @At(value = "INVOKE", target =
            "Lme/jellysquid/mods/sodium/client/render/chunk/occlusion/OcclusionCuller;findVisible(Lme/jellysquid/mods/sodium/client/render/chunk/occlusion/OcclusionCuller$Visitor;Lme/jellysquid/mods/sodium/client/render/viewport/Viewport;FZI)V"))
    private OcclusionCuller.Visitor voxy$collectVisibleSections(OcclusionCuller.Visitor collector) {
        if (IrisUtil.irisShadowActive()) return collector;
        return (section, visible) -> {
            collector.visit(section, visible);
            // An empty build owns its air just as a mesh owns its blocks.
            if (visible && section.isBuilt()) this.voxy$visibleBuiltSections.add(section);
        };
    }

    @Inject(method = "renderLayer", at = @At("HEAD"))
    private void voxy$submitVisibleSections(ChunkRenderMatrices matrices, TerrainRenderPass pass,
                                            double x, double y, double z, CallbackInfo ci) {
        if (pass != DefaultTerrainRenderPasses.SOLID || IrisUtil.irisShadowActive()) return;
        var renderer = ((IGetVoxyRenderSystem) this.level.levelRenderer).voxy$getRenderSystem();
        if (renderer == null) return;
        var coverage = renderer.nearTerrainCoverage;
        coverage.beginSolidPass();
        for (var section : this.voxy$visibleBuiltSections) {
            // Unloading clears the build even if the camera's render list was reused.
            if (section.isBuilt()) coverage.submit(section.getChunkX(), section.getChunkY(), section.getChunkZ());
        }
    }

    @Inject(method = "<init>", at = @At("TAIL"))
    private void voxy$resetChunkTracker(
        ClientLevel level,
        int renderDistance,
        //? if 1.21.1
        //SortBehavior sortBehavior,
        CommandList commandList,
        CallbackInfo ci
    ) {
        this.bottomSectionY = this.level.getMinBuildHeight()>>4;
    }

    @Inject(method = "onChunkRemoved", at = @At("HEAD"))
    private void voxy$injectIngest(int x, int z, CallbackInfo ci) {
        //TODO: Am not quite sure if this is right
        if (VoxyConfig.CONFIG.ingestEnabled && !VoxyCommon.getPlatformUtil().isModLoaded("bobby")) {
            var cccm = (ICheekyClientChunkCache)this.level.getChunkSource();
            if (cccm != null) {
                var chunk = cccm.voxy$cheekyGetChunk(x, z);
                if (chunk != null) {
                    VoxelIngestService.tryAutoIngestChunk(chunk);
                }
            }
        }
    }


    @Inject(method = "onChunkAdded", at = @At("HEAD"))
    private void voxy$ingestOnAdd(int x, int z, CallbackInfo ci) {
        if (this.level.levelRenderer != null && VoxyConfig.CONFIG.ingestEnabled) {
            var cccm = this.level.getChunkSource();
            if (cccm != null) {
                var chunk = cccm.getChunk(x, z, ChunkStatus.FULL, false);
                if (chunk != null) {
                    var system = ((IGetVoxyRenderSystem) this.level.levelRenderer).voxy$getRenderSystem();
                    if (system != null) system.ingestNewNearChunk(chunk);
                    else VoxelIngestService.tryAutoIngestChunk(chunk);
                }
            }
        }
    }

    @Unique private long cachedChunkPos = -1;
    @Unique private int cachedChunkStatus;
    @Unique private int bottomSectionY;

    // Single Stonecutter-driven redirect: annotation target, return type, and final return are generated
    // based on the `1.21.1` flag so we only keep one copy of the body.
    //? if 1.21.1 {
    /*@Redirect(method = "updateSectionInfo", at = @At(value = "INVOKE", target = "Lme/jellysquid/mods/sodium/client/render/chunk/RenderSection;setInfo(Lme/jellysquid/mods/sodium/client/render/chunk/data/BuiltSectionInfo;)Z"))
    *///? } else {
    @Redirect(method = "updateSectionInfo", at = @At(value = "INVOKE", target = "Lme/jellysquid/mods/sodium/client/render/chunk/RenderSection;setInfo(Lme/jellysquid/mods/sodium/client/render/chunk/data/BuiltSectionInfo;)V"))
    //? }
    //? if 1.21.1 {
    /*private boolean
    *///? } else {
    private void
    //? }
    voxy$updateOnUpload(RenderSection instance, BuiltSectionInfo info) {
        boolean wasBuilt = instance.getFlags() != 0;
        int flags = instance.getFlags();
        instance.setInfo(info);
        if (wasBuilt == (instance.getFlags() != 0)) { // Only want to do stuff on change
            //? if 1.21.1 {
            /*return true;
            *///? } else {
            return;
            //? }
        }

        flags |= instance.getFlags();
        if (flags == 0) // Only process things with stuff
            //? if 1.21.1 {
            /*return true;
            *///? } else {
            return;
            //? }

        VoxyRenderSystem system = ((IGetVoxyRenderSystem) (this.level.levelRenderer)).voxy$getRenderSystem();
        if (system == null) {
            //? if 1.21.1 {
            /*return true;
            *///? } else {
            return;
            //? }
        }
        int x = instance.getChunkX(), y = instance.getChunkY(), z = instance.getChunkZ();

        if (wasBuilt && VoxyConfig.CONFIG.ingestEnabled) {
            var tracker = ((AccessorChunkTracker) ChunkTrackerHolder.get(this.level)).getChunkStatus();
            //in theory the cache value could be wrong but is so soso unlikely and at worst means we either duplicate ingest a chunk
            // which... could be bad ;-; or we dont ingest atall which is ok!
            long key = ChunkPos.asLong(x, z);
            if (key != this.cachedChunkPos) {
                this.cachedChunkPos = key;
                this.cachedChunkStatus = tracker.getOrDefault(key, 0);
            }
            if (this.cachedChunkStatus == 3) { //If this chunk still has surrounding chunks
                var cccm = this.level.getChunkSource();
                //var chunk = ((ICheekyClientChunkCache)cccm).voxy$cheekyGetChunk(x, z);
                //Dont thinks need to use cheekyGetChunk here as thats handled by the inject into head of onChunkRemoved
                // but only ingest if the chunkstatus is full and exists
                var chunk = cccm.getChunk(x, z, ChunkStatus.FULL, false);
                if (chunk != null) {
                    var section = chunk.getSection(y - this.bottomSectionY);
                    var lp = this.level.getLightEngine();

                    var csp = SectionPos.of(x, y, z);
                    var blp = lp.getLayerListener(LightLayer.BLOCK).getDataLayerData(csp);
                    var slp = lp.getLayerListener(LightLayer.SKY).getDataLayerData(csp);

                    //Note: we dont do this check and just blindly ingest, it shouldbe ok :tm:
                    //if (blp != null || slp != null)
                    VoxelIngestService.rawIngest(system.getEngine(), section, x, y, z, blp == null ? null : blp.copy(), slp == null ? null : slp.copy());
                }
            }
        }

        //? if 1.21.1 {
        /*return true;
        *///? } else {
        return;
        //? }
    }
}
