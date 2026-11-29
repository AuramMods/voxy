package me.cortex.voxy.client.core.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ColourDepthTextureDataTest {
    @Test
    void changingRgbAloneKeepsTheMeshInputs() {
        var original = sample(0xff00ff00, 800);
        var recolored = sample(0xffff0022, 800);
        assertNotEquals(original, recolored);
        assertTrue(original.sameCoverageAndDepth(recolored));
    }

    @Test
    void changingAlphaOrDepthInvalidatesTheMeshInputs() {
        var original = sample(0xff00ff00, 800);
        assertFalse(original.sameCoverageAndDepth(sample(0xaa00ff00, 800)));
        assertFalse(original.sameCoverageAndDepth(sample(0xff00ff00, 810)));
    }

    private static ColourDepthTextureData sample(int color, int depth) {
        return new ColourDepthTextureData(new int[]{color}, new int[]{depth}, 1, 1);
    }
}
