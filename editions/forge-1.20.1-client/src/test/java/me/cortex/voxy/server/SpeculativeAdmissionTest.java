package me.cortex.voxy.server;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class SpeculativeAdmissionTest {
    @Test void pendingPlayerWorkWinsAndAvailableCapacityReturns() {
        assertEquals(0, ServerLodGenerator.admissionLimit(32, true, true));
        assertEquals(0, ServerLodGenerator.admissionLimit(32, true, false));
        assertEquals(1, ServerLodGenerator.admissionLimit(32, false, true));
        assertEquals(32, ServerLodGenerator.admissionLimit(32, false, false));
        assertEquals(0, ServerLodGenerator.admissionLimit(0, false, true));
    }
}
