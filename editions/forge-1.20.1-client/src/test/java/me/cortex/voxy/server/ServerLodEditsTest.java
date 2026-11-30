package me.cortex.voxy.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerLodEditsTest {
    @Test
    void aSingleEditBecomesEligibleSoonerWhenAPlayerApproaches() {
        var edit = new ServerLodEdits.Pending(100);

        assertFalse(edit.ready(104, true));
        assertTrue(edit.ready(105, true));
        assertFalse(edit.ready(159, false));
        assertTrue(edit.ready(160, false));
    }

    @Test
    void continuousEditsCoalesceUntilTheDistanceSpecificDeadline() {
        var edit = new ServerLodEdits.Pending(100);
        edit.changed(119);
        assertFalse(edit.ready(119, true));
        assertTrue(edit.ready(120, true));

        edit.changed(299);
        assertFalse(edit.ready(299, false));
        assertTrue(edit.ready(300, false));
    }

    @Test
    void failedEditsStayBackedOffEvenAfterNewChanges() {
        var edit = new ServerLodEdits.Pending(100);
        edit.retryAt = 220;
        edit.changed(130);

        assertFalse(edit.ready(219, true));
        assertFalse(edit.ready(219, false));
        assertTrue(edit.ready(220, true));
        assertTrue(edit.ready(220, false));
    }
}
