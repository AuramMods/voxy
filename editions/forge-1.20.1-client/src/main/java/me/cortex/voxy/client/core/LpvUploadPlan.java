package me.cortex.voxy.client.core;

import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.List;

/** Computes which voxels differ from the last volume in world space. */
record LpvUploadPlan(boolean full, List<Box> copies, List<Box> uploads) {
    private static final int MAX_UPLOADS = 48;
    private static final int BRICK = 16;
    static final LpvUploadPlan FULL = new LpvUploadPlan(true, List.of(), List.of());

    record Box(int x, int y, int z, int width, int height, int depth) {
        int volume() {
            return this.width * this.height * this.depth;
        }
    }

    LpvUploadPlan refresh(Box edits, int side) {
        var retained = new ArrayList<Box>();
        for (var copy : this.copies) subtract(retained, copy, edits);
        if (retained.equals(this.copies)) return this;
        if (retained.size() + this.uploads.size() + 1 > MAX_UPLOADS) return FULL;
        int volume = edits.volume();
        for (var upload : this.uploads) volume += upload.volume();
        if (volume >= side * side * side * 3 / 4) return FULL;
        var dirty = new ArrayList<>(this.uploads);
        dirty.add(edits);
        return new LpvUploadPlan(false, List.copyOf(retained), List.copyOf(dirty));
    }

    static LpvUploadPlan compare(int side, int dx, int dy, int dz, ShortBuffer previous, ShortBuffer next) {
        if (dx <= -side || dx >= side || dy <= -side || dy >= side || dz <= -side || dz >= side) return FULL;
        int x0 = Math.max(0, -dx);
        int y0 = Math.max(0, -dy);
        int z0 = Math.max(0, -dz);
        int x1 = Math.min(side, side - dx);
        int y1 = Math.min(side, side - dy);
        int z1 = Math.min(side, side - dz);
        var overlap = new Box(x0, y0, z0, x1 - x0, y1 - y0, z1 - z0);
        int size = side * side * side;
        int budget = size * 3 / 4;
        int changed = size - overlap.volume();
        if (changed >= budget) return FULL;
        var dirty = new ArrayList<Box>();
        add(dirty, 0, 0, 0, x0, side, side);
        add(dirty, x1, 0, 0, side - x1, side, side);
        add(dirty, x0, 0, 0, x1 - x0, y0, side);
        add(dirty, x0, y1, 0, x1 - x0, side - y1, side);
        add(dirty, x0, y0, 0, x1 - x0, y1 - y0, z0);
        add(dirty, x0, y0, z1, x1 - x0, y1 - y0, side - z1);

        // Compare contiguous rows first. Only bands with differences need individual brick tests.
        ShortBuffer oldView = previous.duplicate();
        ShortBuffer newView = next.duplicate();
        int offset = dx + side * (dy + side * dz);
        for (int z = z0; z < z1; z += BRICK) {
            int endZ = Math.min(z + BRICK, z1);
            for (int y = y0; y < y1; y += BRICK) {
                int endY = Math.min(y + BRICK, y1);
                if (bandMatches(oldView, newView, side, offset, x0, x1, y, endY, z, endZ)) continue;
                int dirtyStart = -1;
                for (int x = x0; x < x1; x += BRICK) {
                    int endX = Math.min(x + BRICK, x1);
                    if (matches(previous, next, side, dx, dy, dz, x, y, z, endX, endY, endZ)) {
                        if (dirtyStart >= 0) {
                            addDirtyBand(dirty, dirtyStart, y, z, x - dirtyStart, endY - y, endZ - z);
                            dirtyStart = -1;
                        }
                    } else {
                        if (dirtyStart == -1) dirtyStart = x;
                        changed += (endX - x) * (endY - y) * (endZ - z);
                        if (changed >= budget) return FULL;
                    }
                }
                if (dirtyStart >= 0) addDirtyBand(dirty, dirtyStart, y, z, x1 - dirtyStart, endY - y, endZ - z);
                if (dirty.size() > MAX_UPLOADS) return FULL;
            }
        }
        if (dx == 0 && dy == 0 && dz == 0) return new LpvUploadPlan(false, List.of(), List.copyOf(dirty));

        // The macOS GL bridge may finish texture copies after writing from host memory. Keep their
        // destinations disjoint so the upload cannot be replaced by an older copy of the same texel.
        List<Box> copies = List.of(overlap);
        for (var upload : dirty) {
            var retained = new ArrayList<Box>();
            for (var copy : copies) subtract(retained, copy, upload);
            if (retained.size() + dirty.size() > MAX_UPLOADS) return FULL;
            copies = retained;
        }
        return new LpvUploadPlan(false, List.copyOf(copies), List.copyOf(dirty));
    }

    private static void addDirtyBand(ArrayList<Box> boxes, int x, int y, int z, int width, int height, int depth) {
        // X runs are already contiguous. Join matching Y bands and completed Z slabs
        // without including unchanged texels or changing the disjoint-copy guarantee.
        for (int i = boxes.size() - 1; i >= 0; i--) {
            var prior = boxes.get(i);
            if (prior.x != x || prior.width != width) continue;
            if (prior.z == z && prior.depth == depth && prior.y + prior.height == y) {
                y = prior.y;
                height += prior.height;
            } else if (prior.y == y && prior.height == height && prior.z + prior.depth == z) {
                z = prior.z;
                depth += prior.depth;
            } else {
                continue;
            }
            boxes.remove(i);
        }
        boxes.add(new Box(x, y, z, width, height, depth));
    }

    private static boolean bandMatches(ShortBuffer oldView, ShortBuffer newView, int side, int offset,
                                       int x0, int x1, int y0, int y1, int z0, int z1) {
        for (int z = z0; z < z1; z++) {
            int base = z * side * side;
            if (x1 - x0 == side) {
                if (!rangeMatches(oldView, newView, base + y0 * side, base + y1 * side, offset)) return false;
            } else {
                for (int y = y0; y < y1; y++) {
                    int row = base + y * side;
                    if (!rangeMatches(oldView, newView, row + x0, row + x1, offset)) return false;
                }
            }
        }
        return true;
    }

    private static boolean rangeMatches(ShortBuffer oldView, ShortBuffer newView, int start, int end, int offset) {
        oldView.limit(end + offset).position(start + offset);
        newView.limit(end).position(start);
        return oldView.mismatch(newView) < 0;
    }

    private static void subtract(ArrayList<Box> boxes, Box area, Box removed) {
        int endX = area.x + area.width;
        int endY = area.y + area.height;
        int endZ = area.z + area.depth;
        int x0 = Math.max(area.x, removed.x);
        int y0 = Math.max(area.y, removed.y);
        int z0 = Math.max(area.z, removed.z);
        int x1 = Math.min(endX, removed.x + removed.width);
        int y1 = Math.min(endY, removed.y + removed.height);
        int z1 = Math.min(endZ, removed.z + removed.depth);
        if (x0 >= x1 || y0 >= y1 || z0 >= z1) {
            boxes.add(area);
            return;
        }
        add(boxes, area.x, area.y, area.z, x0 - area.x, area.height, area.depth);
        add(boxes, x1, area.y, area.z, endX - x1, area.height, area.depth);
        add(boxes, x0, area.y, area.z, x1 - x0, y0 - area.y, area.depth);
        add(boxes, x0, y1, area.z, x1 - x0, endY - y1, area.depth);
        add(boxes, x0, y0, area.z, x1 - x0, y1 - y0, z0 - area.z);
        add(boxes, x0, y0, z1, x1 - x0, y1 - y0, endZ - z1);
    }

    private static void add(ArrayList<Box> boxes, int x, int y, int z, int width, int height, int depth) {
        if (width > 0 && height > 0 && depth > 0) boxes.add(new Box(x, y, z, width, height, depth));
    }

    private static boolean matches(ShortBuffer previous, ShortBuffer next, int side, int dx, int dy, int dz,
                                   int x0, int y0, int z0, int x1, int y1, int z1) {
        int offset = dx + (dy + dz * side) * side;
        for (int z = z0; z < z1; z++) {
            for (int y = y0; y < y1; y++) {
                int row = (y + z * side) * side;
                for (int x = x0; x < x1; x++) {
                    int index = row + x;
                    if (previous.get(index + offset) != next.get(index)) return false;
                }
            }
        }
        return true;
    }
}
