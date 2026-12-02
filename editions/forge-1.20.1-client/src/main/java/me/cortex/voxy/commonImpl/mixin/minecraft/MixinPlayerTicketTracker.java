package me.cortex.voxy.commonImpl.mixin.minecraft;

import me.cortex.voxy.server.PlayerChunkDemand;
import net.minecraft.server.level.DistanceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.server.level.DistanceManager$PlayerTicketTracker")
abstract class MixinPlayerTicketTracker {
    @Unique private PlayerChunkDemand voxy$playerChunkDemand;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void voxy$rememberDistanceManager(DistanceManager manager, int distance, CallbackInfo callback) {
        this.voxy$playerChunkDemand = (PlayerChunkDemand) manager;
    }

    @Inject(method = "onLevelChange(JIZZ)V", at = @At("HEAD"))
    private void voxy$trackPlayerRequest(long position, int distance, boolean hadTicket, boolean needsTicket,
                                         CallbackInfo callback) {
        // Observe demand before vanilla queues the ticket. Counting issued tickets alone misses throttled requests.
        if (hadTicket != needsTicket) {
            this.voxy$playerChunkDemand.voxy$updatePlayerChunkDemand(position, needsTicket);
        }
    }
}
