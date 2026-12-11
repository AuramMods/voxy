package me.cortex.voxy.client.core.rendering.building;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;

/** Scratch storage owned by a mesh worker. Published meshes get a separate array. */
final class MeshModelInputs {
    private final long[] seen = new long[256];
    private final IntOpenHashSet sparse = new IntOpenHashSet();
    private final IntArrayList ids = new IntArrayList();
    private int last;

    int track(int id) {
        if (id != last) {
            last = id;
            int word = id >>> 6;
            if (word < seen.length) {
                long bit = 1L << (id & 63);
                if ((seen[word] & bit) == 0) {
                    seen[word] |= bit;
                    ids.add(id);
                }
            } else if (sparse.add(id)) {
                ids.add(id);
            }
        }
        return id;
    }

    void clear() {
        for (int i = 0; i < ids.size(); i++) {
            int word = ids.getInt(i) >>> 6;
            if (word < seen.length) seen[word] = 0;
        }
        sparse.clear();
        ids.clear();
        last = 0;
    }

    int[] snapshot() {
        return ids.isEmpty() ? null : ids.toIntArray();
    }
}
