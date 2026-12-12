package me.cortex.voxy.commonImpl.mixin.minecraft;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import me.cortex.voxy.server.PlayerChunkDemand;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(DistanceManager.class)
abstract class MixinDistanceManager implements PlayerChunkDemand {
    @Unique private final LongLinkedOpenHashSet voxy$pendingPlayerChunks = new LongLinkedOpenHashSet();

    @Override
    public void voxy$updatePlayerChunkDemand(long position, boolean requested) {
        if (requested) {
            this.voxy$pendingPlayerChunks.add(position);
        } else {
            this.voxy$pendingPlayerChunks.remove(position);
        }
    }

    @Override
    public boolean voxy$hasPendingPlayerChunks(ServerChunkCache cache) {
        var chunks = (AccessorServerChunkCache) cache;
        while (!this.voxy$pendingPlayerChunks.isEmpty()) {
            long position = this.voxy$pendingPlayerChunks.firstLong();
            var holder = chunks.voxy$visibleChunk(position);
            if (holder == null) return true;
            var ready = holder.getEntityTickingChunkFuture();
            if (!ready.isDone() || ready.isCompletedExceptionally()
                    || ready.getNow(ChunkHolder.UNLOADED_LEVEL_CHUNK).left().isEmpty()) {
                return true;
            }
            this.voxy$pendingPlayerChunks.removeFirstLong();
        }
        return false;
    }
}
