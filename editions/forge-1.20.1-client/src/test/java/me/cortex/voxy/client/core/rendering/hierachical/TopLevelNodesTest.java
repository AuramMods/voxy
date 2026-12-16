package me.cortex.voxy.client.core.rendering.hierachical;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class TopLevelNodesTest {
    @Test
    void appendsOnceAndOnlyRewritesSeparatedSwaps() {
        var nodes = new TopLevelNodes(200_000);
        for (int id = 0; id < 200_000; id++) nodes.add(id);
        var writes = new ArrayList<Integer>();
        nodes.flush((ids, first, count) -> writes.add(count));
        assertEquals(java.util.List.of(200_000), writes);
        nodes.remove(0);
        nodes.remove(100_000);
        nodes.remove(199_999);
        writes.clear();
        nodes.flush((ids, first, count) -> {
            assertEquals(1, count);
            writes.add(first);
            assertEquals(first == 0 ? 199_997 : 199_998, ids[first]);
        });
        assertEquals(java.util.List.of(0, 100_000), writes);
        nodes.flush((ids, first, count) -> fail("Second traversal must reuse the uploaded list"));
    }

    @Test
    void discardedTailIsNeverWrittenAndCanRegrow() {
        var nodes = new TopLevelNodes(2);
        nodes.add(1);
        nodes.add(2);
        assertThrows(IllegalStateException.class, () -> nodes.add(3));
        nodes.remove(1);
        nodes.remove(2);
        nodes.flush((ids, first, count) -> fail("No live nodes"));
        nodes.add(3);
        assertThrows(IllegalStateException.class, () -> nodes.add(3));
        assertThrows(IllegalStateException.class, () -> nodes.remove(4));
        var mirror = new int[2];
        nodes.flush((ids, first, count) -> System.arraycopy(ids, first, mirror, first, count));
        assertArrayEquals(new int[]{3, 0}, mirror);
    }

    @Test
    void flushedPrefixMatchesImmediateWritesAcrossRandomBatches() {
        var random = new Random(42);
        var immediate = new ArrayList<Integer>();
        var mirror = new int[8192];
        var nodes = new TopLevelNodes(mirror.length);
        int nextId = 0;
        for (int batch = 0; batch < 1200; batch++) {
            int changes = random.nextInt(128);
            for (int change = 0; change < changes; change++) {
                if (immediate.isEmpty() || (immediate.size() < mirror.length && random.nextInt(10) < 6)) {
                    nodes.add(nextId);
                    immediate.add(nextId++);
                } else {
                    int slot = random.nextInt(immediate.size());
                    nodes.remove(immediate.get(slot));
                    int moved = immediate.remove(immediate.size() - 1);
                    if (slot < immediate.size()) immediate.set(slot, moved);
                }
            }
            assertEquals(immediate.size(), nodes.size());
            nodes.flush((ids, first, count) -> {
                assertTrue(count > 0 && first + count <= nodes.size());
                System.arraycopy(ids, first, mirror, first, count);
            });
            for (int slot = 0; slot < immediate.size(); slot++) assertEquals(immediate.get(slot).intValue(), mirror[slot]);
        }
    }
}
