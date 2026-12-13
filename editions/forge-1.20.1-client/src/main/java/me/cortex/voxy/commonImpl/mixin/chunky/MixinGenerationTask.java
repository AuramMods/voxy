package me.cortex.voxy.commonImpl.mixin.chunky;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import me.cortex.voxy.commonImpl.ChunkyTaskBudget;
import me.cortex.voxy.commonImpl.ChunkyTaskHooks;
import net.minecraft.world.level.ChunkPos;
import org.popcraft.chunky.GenerationTask;
import org.popcraft.chunky.GenerationTask.Progress;
import org.popcraft.chunky.platform.Sender;
import org.popcraft.chunky.shape.Shape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.LongConsumer;
import java.util.function.LongPredicate;

@Pseudo
@Mixin(targets = "org.popcraft.chunky.GenerationTask", remap = false)
abstract class MixinGenerationTask implements ChunkyTaskHooks {
    @Unique private LongPredicate voxy$inBounds;
    @Unique private LongConsumer voxy$completedChunk;
    @Unique private ChunkyTaskBudget voxy$budget;

    @Override
    public void voxy$ownTask(LongPredicate inBounds, LongConsumer completedChunk, ChunkyTaskBudget budget) {
        this.voxy$inBounds = inBounds;
        this.voxy$completedChunk = completedChunk;
        this.voxy$budget = budget;
    }

    @ModifyExpressionValue(method = "run", at = @At(value = "INVOKE", target =
            "Lorg/popcraft/chunky/iterator/ChunkIterator;hasNext()Z"))
    private boolean voxy$awaitCapacity(boolean hasNext) {
        if (!hasNext || this.voxy$budget == null) return hasNext;
        try {
            return this.voxy$budget.acquire();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            var task = (GenerationTask) (Object) this;
            task.stop(task.isCancelled());
            return false;
        }
    }

    @Inject(method = "update", at = @At("HEAD"))
    private void voxy$completePosition(int x, int z, boolean generated, CallbackInfo ci) {
        if (this.voxy$budget != null) this.voxy$budget.complete();
    }

    @Inject(method = "stop", at = @At("RETURN"))
    private void voxy$wakeWorker(boolean cancelled, CallbackInfo ci) {
        if (this.voxy$budget != null) this.voxy$budget.stop();
    }

    @WrapWithCondition(method = "update", at = @At(value = "INVOKE", target =
            "Lorg/popcraft/chunky/GenerationTask$Progress;sendUpdate(Lorg/popcraft/chunky/platform/Sender;)V"))
    private boolean voxy$showProgress(Progress progress, Sender console) {
        return this.voxy$completedChunk == null;
    }

    @WrapWithCondition(method = "run", at = @At(value = "INVOKE", target =
            "Lorg/popcraft/chunky/platform/Sender;sendMessagePrefixed(Ljava/lang/String;[Ljava/lang/Object;)V"))
    private boolean voxy$showStop(Sender console, String message, Object[] arguments) {
        return this.voxy$completedChunk == null;
    }

    @WrapOperation(method = "run", at = @At(value = "INVOKE", target =
            "Lorg/popcraft/chunky/shape/Shape;isBounding(DD)Z"))
    private boolean voxy$applyWorldBorder(Shape shape, double x, double z, Operation<Boolean> original) {
        return original.call(shape, x, z) && (this.voxy$inBounds == null
                || this.voxy$inBounds.test(ChunkPos.asLong((int) x >> 4, (int) z >> 4)));
    }

    // Chunky reaches this call for completed requests, after the world future resolves.
    @Inject(method = "update", at = @At(value = "INVOKE", target =
            "Lorg/popcraft/chunky/util/RegionCache$WorldState;setGenerated(II)V"))
    private void voxy$collectChunk(int x, int z, boolean generated, CallbackInfo ci) {
        if (this.voxy$completedChunk != null) this.voxy$completedChunk.accept(ChunkPos.asLong(x, z));
    }
}
