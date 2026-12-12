package me.cortex.voxy.client.core.rendering.building;

import me.cortex.voxy.client.core.util.ScanMesher2D;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ConnectedFaceMeshingTest {
    @Test
    void modelVariantsPreserveOtherQuadBitsAndOnlyEqualVariantsMerge() {
        long modelMask = 0xffffL << 26;
        long quad = (12L << 26) | (105L << 55) | (15L << 46) | 0b101;
        long left = RenderDataFactory.replaceFaceModel(quad, 30024);
        long middle = RenderDataFactory.replaceFaceModel(quad, 30025);
        assertEquals(quad & ~modelMask, left & ~modelMask);
        assertEquals(30024, (left & modelMask) >>> 26);
        assertEquals(30025, (middle & modelMask) >>> 26);

        var sizes = new ArrayList<Integer>();
        var mesher = new ScanMesher2D() {
            @Override
            protected void emitQuad(int x, int z, int length, int width, long data) {
                sizes.add(length * width);
            }
        };
        mesher.putNext(left);
        mesher.putNext(middle);
        mesher.putNext(middle);
        mesher.endRow();
        mesher.finish();
        assertEquals(List.of(1, 2), sizes);
    }
}
