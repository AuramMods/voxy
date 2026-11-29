package me.cortex.voxy.client.core.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BiomeBlendPaletteTest {
    @Test
    void seasonalChangesKeepRowsStableAndInvalidateOnlyDependentModels() {
        var palette = new BiomeBlendPalette();
        int[] initial = {0xFFFFFFFF, 0xFF000000};
        palette.mirrorRow(7, 0, index -> initial[index], 2);
        palette.mirrorRow(9, 2, index -> initial[index], 2);

        var old = palette.snapshot();
        var next = old.colours().clone();
        next[0] = 0xFF427381;
        palette.publishTintColours(next, new int[]{7});

        var updated = palette.snapshot();
        assertSame(old.rowBaseByModelId(), updated.rowBaseByModelId());
        assertEquals(0xFFFFFF, old.colourOf(7, 0));
        assertEquals(0x427381, updated.colourOf(7, 0));
        assertEquals(0, updated.colourOf(7, 1));
        assertTrue(palette.hasNewerTint(old.tintRevision(), new int[]{7}));
        assertFalse(palette.hasNewerTint(old.tintRevision(), new int[]{9}));
        assertFalse(palette.hasNewerTint(updated.tintRevision(), new int[]{7}));
    }
}
