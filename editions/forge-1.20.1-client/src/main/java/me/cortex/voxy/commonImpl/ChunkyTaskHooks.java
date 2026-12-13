package me.cortex.voxy.commonImpl;

import java.util.function.LongConsumer;
import java.util.function.LongPredicate;

public interface ChunkyTaskHooks {
    void voxy$ownTask(LongPredicate inBounds, LongConsumer completedChunk, ChunkyTaskBudget budget);
}
