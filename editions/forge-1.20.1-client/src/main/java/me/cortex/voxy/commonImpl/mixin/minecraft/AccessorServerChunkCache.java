package me.cortex.voxy.commonImpl.mixin.minecraft;

import com.mojang.datafixers.util.Either;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.concurrent.CompletableFuture;

@Mixin(ServerChunkCache.class)
public interface AccessorServerChunkCache {
    @Invoker("getVisibleChunkIfPresent")
    ChunkHolder voxy$visibleChunk(long position);

    @Invoker("getChunkFutureMainThread")
    CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> voxy$pollChunk(
            int x, int z, ChunkStatus status, boolean addUnknownTicket);
}
