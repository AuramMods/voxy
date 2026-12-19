package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.VoxyClientInstance;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.network.ClientLodStream;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import me.cortex.voxy.server.LocalLodTerrain;
import me.cortex.voxy.server.ServerLodService;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.server.packs.resources.ResourceManager;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public abstract class MixinLevelRenderer implements IGetVoxyRenderSystem {
    @Shadow private @Nullable ClientLevel level;
    @Unique private VoxyRenderSystem renderer;
    @Unique private Object voxy$pendingCreation;
    @Unique private LocalLodTerrain voxy$localTerrain;

    @Override
    public VoxyRenderSystem voxy$getRenderSystem() {
        return this.renderer;
    }

    @Inject(method = "allChanged()V", at = @At("RETURN"))
    private void voxy$ensureRenderer(CallbackInfo ci) {
        if (this.renderer != null) {
            this.renderer.refreshVanillaCoverage();
        } else if (this.level != null && this.voxy$pendingCreation == null) {
            var client = Minecraft.getInstance();
            if (client.levelRenderer == (Object) this && ClientLodStream.isChangingDimension(this.level.dimension().location())) {
                Object request = new Object();
                this.voxy$pendingCreation = request;
                client.tell(() -> {
                    if (this.voxy$pendingCreation == request) this.voxy$createRenderer();
                });
            } else {
                this.voxy$createRenderer();
            }
        }
    }

    @Inject(method = "onResourceManagerReload", at = @At("RETURN"))
    private void voxy$refreshResourceIntegrations(ResourceManager manager, CallbackInfo ci) {
        LodPipelineHooks.onResourceReload();
        if (this.renderer != null) this.renderer.reloadResources();
    }

    @Inject(method = "setLevel", at = @At("HEAD"))
    private void voxy$captureSetWorld(ClientLevel world, CallbackInfo ci) {
        if (this.level != world) {
            this.voxy$shutdownRenderer();
        }
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void voxy$startMeshBuildGracePeriod(CallbackInfo ci) {
        if (this.renderer != null) this.renderer.frameRendered();
    }

    @Inject(method = "close", at = @At("HEAD"), remap = false)
    private void voxy$injectClose(CallbackInfo ci) {
        this.voxy$shutdownRenderer();
    }

    @Override
    public void voxy$shutdownRenderer() {
        this.voxy$pendingCreation = null;
        IrisUtil.CAPTURED_VIEWPORT_PARAMETERS = null;
        if (this.voxy$localTerrain != null) this.voxy$localTerrain.stopUpdates();
        try {
            if (this.renderer != null) this.renderer.shutdown();
        } finally {
            this.renderer = null;
            if (this.voxy$localTerrain != null) {
                this.voxy$localTerrain.close();
                this.voxy$localTerrain = null;
            }
        }
    }

    @Override
    public void voxy$createRenderer() {
        this.voxy$pendingCreation = null;
        if (this.renderer != null) return;
        if (!VoxyConfig.CONFIG.enabled) {
            Logger.info("Not creating renderer due to disabled");
            return;
        }
        if (this.level == null) {
            Logger.error("Not creating renderer due to null world");
            return;
        }
        if (!VoxyConfig.CONFIG.isRenderingEnabled(this.level.dimension().location())) {
            Logger.info("Not creating renderer because rendering is disabled for " + this.level.dimension().location());
            return;
        }
        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        if (instance == null) {
            Logger.error("Not creating renderer due to null instance");
            return;
        }
        var localTerrain = ServerLodService.openLocalTerrain(Minecraft.getInstance().getSingleplayerServer(),
                this.level.dimension());
        WorldEngine world = localTerrain == null ? WorldIdentifier.ofEngine(this.level) : localTerrain.world();
        if (world == null) {
            Logger.error("Null world selected");
            return;
        }
        try {
            this.renderer = new VoxyRenderSystem(world, instance.getServiceManager());
            this.voxy$localTerrain = localTerrain;
        } catch (RuntimeException e) {
            if (IrisUtil.irisShaderPackEnabled()) {
                IrisUtil.disableIrisShaders();
            } else {
                throw e;
            }
        } finally {
            if (this.renderer == null && localTerrain != null) localTerrain.close();
        }
        instance.updateDedicatedThreads();
    }
}
