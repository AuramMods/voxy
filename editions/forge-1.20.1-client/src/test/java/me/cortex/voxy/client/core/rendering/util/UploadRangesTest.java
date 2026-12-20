package me.cortex.voxy.client.core.rendering.util;

import me.cortex.voxy.common.util.AllocationArena;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UploadRangesTest {
    private record Span(long address, long size) {}

    private final List<Span> flushed = new ArrayList<>();
    private final UploadRanges ranges = new UploadRanges(64, (address, size) -> flushed.add(new Span(address, size)));

    @Test
    void retiringAnOlderRawFrameDoesNotReleaseTheNextOne() {
        assertEquals(0, ranges.reserve(16));
        ranges.commit();
        ranges.commit();
        var first = ranges.endFrame();
        assertEquals(16, ranges.reserve(16));
        ranges.commit();
        var second = ranges.endFrame();
        ranges.retire(first);
        assertEquals(List.of(new Span(0, 16), new Span(16, 16)), flushed);
        assertEquals(32, ranges.reserve(32));
        assertEquals(0, ranges.reserve(16));
        assertEquals(AllocationArena.SIZE_LIMIT, ranges.reserve(16));
        ranges.retire(second);
        assertEquals(16, ranges.reserve(16));
    }

    @Test
    void pressureCannotFenceUnissuedCopiesOrReuseOpenPointers() {
        assertEquals(0, ranges.reserve(64));
        assertEquals(AllocationArena.SIZE_LIMIT, ranges.reserve(16));
        assertThrows(IllegalStateException.class, ranges::endFrame);
        assertTrue(flushed.isEmpty());
        ranges.commit();
        assertEquals(AllocationArena.SIZE_LIMIT, ranges.reserve(16));
        var submitted = ranges.endFrame();
        assertEquals(AllocationArena.SIZE_LIMIT, ranges.reserve(16));
        assertEquals(List.of(new Span(0, 64)), flushed);
        ranges.retire(submitted);
        assertEquals(0, ranges.reserve(64));
    }

    @Test
    void splitBatchFlushesOnlyAfterWritesAndOnlyOnce() {
        assertEquals(0, ranges.reserve(16));
        ranges.commit();
        var first = ranges.endFrame();
        assertEquals(16, ranges.reserve(16));
        ranges.commit();
        var middle = ranges.endFrame();
        ranges.retire(first);
        flushed.clear();
        assertEquals(0, ranges.reserve(16));
        assertEquals(32, ranges.reserve(16));
        assertEquals(48, ranges.reserve(16));
        assertTrue(flushed.isEmpty());
        ranges.commit();
        ranges.commit();
        assertEquals(List.of(new Span(0, 16), new Span(32, 32)), flushed);
        var split = ranges.endFrame();
        ranges.retire(middle);
        ranges.retire(split);
        assertEquals(0, ranges.reserve(64));
    }
}
