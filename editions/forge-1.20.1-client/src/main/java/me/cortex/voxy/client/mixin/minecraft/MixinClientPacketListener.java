package me.cortex.voxy.client.mixin.minecraft;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.cortex.voxy.client.ClientSessionEvents;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public class MixinClientPacketListener {
    @Unique private LocalPlayer voxy$positionedPlayer;

    @Inject(method = "handleLogin", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;setLevel(Lnet/minecraft/client/multiplayer/ClientLevel;)V", shift = At.Shift.BEFORE))
    private void voxy$init(ClientboundLoginPacket packet, CallbackInfo ci) {
        if (!ClientSessionEvents.inSession) {
            ClientSessionEvents.sessionStart();
        }
    }

    @WrapOperation(method = "handleMovePlayer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/player/Player;setPos(DDD)V"))
    private void voxy$boostMeshJobsAfterTeleport(Player player, double x, double y, double z, Operation<Void> original) {
        var localPlayer = (LocalPlayer) player;
        // Join and respawn replace the local player and send a new initial position.
        boolean movedInSameWorld = localPlayer == this.voxy$positionedPlayer
                && (player.getX() != x || player.getY() != y || player.getZ() != z);
        original.call(player, x, y, z);
        this.voxy$positionedPlayer = localPlayer;
        if (movedInSameWorld) {
            var renderer = IGetVoxyRenderSystem.getNullable();
            if (renderer != null) renderer.boostMeshJobsAfterTeleport();
        }
    }
}
