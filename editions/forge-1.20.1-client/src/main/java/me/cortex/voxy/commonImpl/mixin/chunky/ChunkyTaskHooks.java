package me.cortex.voxy.commonImpl.mixin.chunky;

import java.util.function.LongConsumer;
import java.util.function.LongPredicate;

public interface ChunkyTaskHooks {
    void voxy$ownTask(LongPredicate inBounds, LongConsumer completedChunk);
}
