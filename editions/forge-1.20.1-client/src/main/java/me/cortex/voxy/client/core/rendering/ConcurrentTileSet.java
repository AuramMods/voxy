package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

/** Each stripe owns its primitive keys and serves as their monitor. */
final class ConcurrentTileSet {
    private final LongOpenHashSet[] stripes = new LongOpenHashSet[16];

    ConcurrentTileSet() {
        for (int i = 0; i < stripes.length; i++) stripes[i] = new LongOpenHashSet();
    }

    private LongOpenHashSet stripe(long key) {
        return stripes[(int) HashCommon.mix(key) & (stripes.length - 1)];
    }

    void add(long key) {
        var stripe = stripe(key);
        synchronized (stripe) {
            stripe.add(key);
        }
    }

    boolean remove(long key) {
        var stripe = stripe(key);
        synchronized (stripe) {
            return stripe.remove(key);
        }
    }
}
