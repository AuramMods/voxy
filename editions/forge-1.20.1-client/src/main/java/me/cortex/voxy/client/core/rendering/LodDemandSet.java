package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.common.world.WorldEngine;

import java.util.List;

/** The cameras sharing one world's mesh residency. The main camera is first when present. */
record LodDemandSet(List<LodDemandView> views, boolean hasMainView) {
    LodDemandView primary() {
        return this.views.get(0);
    }

    boolean retains(long key) {
        for (int i = 0; i < this.views.size(); i++) {
            var view = this.views.get(i);
            if (view.inRetentionRange(key)) return true;
        }
        return false;
    }

    boolean visible(long key) {
        return this.visibleFrom(key, 0);
    }

    boolean visibleThroughPortal(long key) {
        return this.visibleFrom(key, this.hasMainView ? 1 : 0);
    }

    private boolean visibleFrom(long key, int firstView) {
        for (int i = firstView; i < this.views.size(); i++) {
            if (Double.isFinite(this.views.get(i).visibleDistanceSquared(key))) return true;
        }
        return false;
    }

    boolean refines(long key, double distanceMarginSquared) {
        int detail = WorldEngine.getLevel(key);
        for (int i = 0; i < this.views.size(); i++) {
            var view = this.views.get(i);
            if (view.refines(detail, view.visibleDistanceSquared(key) / distanceMarginSquared)) return true;
        }
        return false;
    }
}
