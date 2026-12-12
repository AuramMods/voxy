package me.cortex.voxy.server;

import net.minecraft.server.level.ServerChunkCache;

public interface PlayerChunkDemand {
    void voxy$updatePlayerChunkDemand(long position, boolean requested);

    boolean voxy$hasPendingPlayerChunks(ServerChunkCache cache);
}
