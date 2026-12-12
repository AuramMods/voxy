package me.cortex.voxy.common.world;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SurfaceDataCoverageTest {
    @Test
    void checksTheRequiredBitsEvenWhenOtherInputsMakeUpTheCount() {
        // An LOD 1 tile covers four 16-block inputs per axis in one bitmap word.
        long bottomTwoSlices = 0xffff_ffffL;
        var incomplete = SurfaceDataCoverage.fromWords(1, new long[]{(bottomTwoSlices >>> 1) | (1L << 32)});
        var complete = SurfaceDataCoverage.fromWords(1, new long[]{bottomTwoSlices});

        assertTrue(incomplete.hasMissingTerrainInputs(0, 0, 32));
        assertFalse(complete.hasMissingTerrainInputs(0, 0, 32));
        assertFalse(complete.hasMissingTerrainInputs(0, 16, 32));
        assertTrue(complete.hasMissingTerrainInputs(0, 0, 33));
    }

    @Test
    void keepsLegacyTilesAndFullyCoveredTilesEligible() {
        assertFalse(SurfaceDataCoverage.legacy(4).hasMissingTerrainInputs(0, -64, 320));
        assertFalse(SurfaceDataCoverage.raw(4).hasMissingTerrainInputs(0, -64, 320));
    }
}
