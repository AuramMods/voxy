package me.cortex.voxy.client.core;

import org.junit.jupiter.api.Test;

import java.nio.ShortBuffer;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class LpvUploadPlanTest {
    private static final int SIDE = 64;

    @Test
    void reproducesTheFullImageAcrossTranslatedEditsAndUnloads() {
        var random = new Random(502);
        for (int index = 0; index < 50; index++) {
            int dx = random.nextInt(21) - 10;
            int dy = random.nextInt(13) - 6;
            int dz = random.nextInt(21) - 10;
            var before = ShortBuffer.allocate(SIDE * SIDE * SIDE);
            var next = ShortBuffer.allocate(before.capacity());
            for (int z = 0; z < SIDE; z++) {
                for (int y = 0; y < SIDE; y++) {
                    for (int x = 0; x < SIDE; x++) {
                        before.put(index(x,y,z), sample(x - 43,y - 60,z - 160));
                        next.put(index(x,y,z), sample(x - 43 + dx,y - 60 + dy,z - 160 + dz));
                    }
                }
            }
            next.put(index(26, 29, 37), (short) 42);
            next.put(index(41, 35, 22), (short) 0);
            var delta = LpvUploadPlan.compare(SIDE, dx, dy, dz, before, next);
            assertFalse(delta.full());
            var result = ShortBuffer.allocate(before.capacity());
            if (dx == 0 && dy == 0 && dz == 0) result.put(0, before, 0, before.capacity());
            for (var upload : delta.uploads()) copy(result, next, upload, 0, 0, 0);
            // The copy must never overwrite an upload, even if the driver completes it later.
            for (var retained : delta.copies()) copy(result, before, retained, dx, dy, dz);
            assertEquals(next, result);
        }
    }

    @Test
    void unchangedInputDoesNotUploadAndTeleportsRequestAFullUpload() {
        var data = ShortBuffer.allocate(SIDE * SIDE * SIDE);
        assertTrue(LpvUploadPlan.compare(SIDE, 0, 0, 0, data, data).uploads().isEmpty());
        var edited = ShortBuffer.allocate(data.capacity());
        edited.put(index(21, 30, 9), (short) 770);
        var partial = LpvUploadPlan.compare(SIDE, 0, 0, 0, data, edited);
        assertFalse(partial.full());
        assertTrue(partial.copies().isEmpty());
        assertEquals(1, partial.uploads().size());
        copy(data, edited, partial.uploads().get(0), 0, 0, 0);
        assertEquals(edited, data);
        for (int shift : new int[] {-70, SIDE, 70}) {
            assertTrue(LpvUploadPlan.compare(SIDE, shift, 0, 0, data, data).full());
        }
    }

    @Test
    void touchingBrickRowsAndSlabsUseOneUpload() {
        var before = ShortBuffer.allocate(SIDE * SIDE * SIDE);
        var after = ShortBuffer.allocate(before.capacity());
        for (int z : new int[]{0, 16}) {
            for (int y : new int[]{0, 16}) after.put(index(2, y, z), (short) 1);
        }
        var plan = LpvUploadPlan.compare(SIDE, 0, 0, 0, before, after);
        assertEquals(java.util.List.of(new LpvUploadPlan.Box(0, 0, 0, 16, 32, 32)), plan.uploads());
    }

    private static void copy(ShortBuffer target, ShortBuffer source, LpvUploadPlan.Box box, int dx, int dy, int dz) {
        for (int z = box.z(); z < box.z() + box.depth(); z++) {
            for (int y = box.y(); y < box.y() + box.height(); y++) {
                for (int x = box.x(); x < box.x() + box.width(); x++) {
                    target.put(index(x,y,z), source.get(index(x+dx,y+dy,z+dz)));
                }
            }
        }
    }

    private static int index(int x, int y, int z) {
        return x + SIDE * (y + SIDE * z);
    }

    private static short sample(int x, int y, int z) {
        return (short) ((x * 17 + y * 31 + z * 269 + x * y * z) & 2047);
    }
}
