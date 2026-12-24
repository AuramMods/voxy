package me.cortex.voxy.client.core.rendering;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShadowDepthCacheTest {
    private static final float INTERVAL = 2.0f;
    private static final float SUN_TURN_PER_TICK = (float) (2 * Math.PI / 24000);

    /** Matches Oculus's ShadowMatrices.createModelViewMatrix for Bliss's -35 degree sun path. */
    private static Matrix4f lightView(float sunAngle, double x, double y, double z) {
        float half = INTERVAL / 2;
        return new Matrix4f().translate(0, 0, -100).rotateX((float) Math.toRadians(90))
                .rotateZ(sunAngle).rotateX((float) Math.toRadians(-35))
                .translate((float) x % INTERVAL - half, (float) y % INTERVAL - half, (float) z % INTERVAL - half);
    }

    private static Vector3f shift(double[] old, double[] now) {
        var shift = new Vector3f();
        ShadowDepthCache.lightShift(lightView(0.7f, old[0], old[1], old[2]), old[0], old[1], old[2],
                lightView(0.7f, now[0], now[1], now[2]), now[0], now[1], now[2], shift);
        return shift;
    }

    @Test
    void movingWithinOneGridCellKeepsTheMapInPlace() {
        double[] start = {10_000.1, 70.2, -4_321.9};
        assertTrue(shift(start, new double[] {10_001.9, 71.7, -4_320.1}).length() < 1.0f / 32.0f);
        assertEquals(0.0f, shift(start, start).length());
    }

    @Test
    void crossingGridCellsShiftsHeldPositionsOntoTheCurrentMap() {
        double[] start = {101.9, 71.9, -40.1};
        assertEquals(INTERVAL, shift(start, new double[] {102.1, 71.9, -40.1}).length(), 1e-3f);
        double[] now = {109.3, 66.2, -31.7};
        double[] block = {80.5, 64.5, -90.5};
        var held = lightView(0.7f, start[0], start[1], start[2]).transformPosition(
                new Vector3f((float) (block[0] - start[0]), (float) (block[1] - start[1]), (float) (block[2] - start[2])));
        var current = lightView(0.7f, now[0], now[1], now[2]).transformPosition(
                new Vector3f((float) (block[0] - now[0]), (float) (block[1] - now[1]), (float) (block[2] - now[2])));
        assertTrue(held.add(shift(start, now)).distance(current) < 1e-3f);
    }

    @Test
    void sunTurnGrowsPastTheHoldLimitAfterAFewTicks() {
        var start = lightView(0.7f, 100.2, 70.5, 40.3);
        assertTrue(ShadowDepthCache.lightTurn(start, lightView(0.7f + 2 * SUN_TURN_PER_TICK, 101.4, 70.9, 41.6)) < 1.0f / 1024.0f);
        assertTrue(ShadowDepthCache.lightTurn(start, lightView(0.7f + 6 * SUN_TURN_PER_TICK, 101.4, 70.9, 41.6)) > 1.0f / 1024.0f);
    }
}
