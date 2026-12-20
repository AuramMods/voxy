package me.cortex.voxy.client.core.rendering.building;

import it.unimi.dsi.fastutil.longs.LongSet;
import me.cortex.voxy.common.world.WorldEngine;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DirectMeshQueuesTest {
    @Test
    void visibleAndPreviewWinButWaitingForThemDoesNotBlockBackground() {
        var queues = new DirectMeshQueues<Long>(Long::compare, key -> key);
        long near = WorldEngine.getWorldSectionId(0, 3, 0, 1);
        long preview = WorldEngine.getWorldSectionId(1, 2, 0, 1);
        long far = WorldEngine.getWorldSectionId(4, 5, 0, 1);
        long behind = WorldEngine.getWorldSectionId(4, -5, 0, 1);
        queues.setView(LongSet.of(near, preview, far));
        queues.admit(0, true);
        queues.add(behind);
        queues.add(far);
        queues.add(preview);
        queues.add(near);
        assertEquals(3, queues.schedulable());
        assertEquals(near, queues.poll());
        assertEquals(preview, queues.poll());
        assertEquals(behind, queues.poll());
        assertNull(queues.poll());
        queues.admit(4, false);
        assertEquals(far, queues.poll());
    }

    @Test
    void aTurnPromotesQueuedWorkWithoutRebuildingIt() {
        var queues = new DirectMeshQueues<Long>(Long::compare, key -> key);
        long front = WorldEngine.getWorldSectionId(0, 0, 0, 1);
        long back = WorldEngine.getWorldSectionId(0, 0, 0, -1);
        queues.setView(LongSet.of(front));
        queues.add(front);
        queues.add(back);
        queues.setView(LongSet.of(back));
        assertEquals(back, queues.poll());
        assertEquals(front, queues.poll());
        assertEquals(0, queues.schedulable());
    }
}
