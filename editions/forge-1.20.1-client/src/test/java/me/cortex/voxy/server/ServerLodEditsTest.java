package me.cortex.voxy.server;

import org.junit.jupiter.api.Test;

import java.io.EOFException;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        edit.retryAfterFailure(120);
        edit.changed(130);

        assertFalse(edit.ready(219, true));
        assertFalse(edit.ready(219, false));
        assertTrue(edit.ready(220, true));
        assertTrue(edit.ready(220, false));
    }

    @Test
    void unavailableColumnsUseIncreasingDelayWithACap() {
        var edit = new ServerLodEdits.Pending(100);
        edit.writingStamp = edit.stamp;
        int now = 110;
        for (int delay : new int[] {100, 200, 400, 800, 1200, 1200}) {
            edit.deferUnavailable(now);
            assertFalse(edit.canRetry(now + delay - 1));
            assertTrue(edit.canRetry(now + delay));
            now += delay;
        }

        edit.deferUnavailable(now);
        assertFalse(edit.canRetry(now));
        edit.chunkAvailable();
        assertTrue(edit.canRetry(now));
        edit.writingStamp = edit.stamp;
        edit.deferUnavailable(now);
        assertEquals(now + 100, edit.retryAt);
    }

    @Test
    void saveOrLoadDuringTheDiskReadPreventsAStaleMissFromDelayingTheEdit() {
        var edit = new ServerLodEdits.Pending(100);
        edit.writingStamp = edit.stamp;
        edit.readingSaved = true;

        edit.chunkAvailable();
        assertEquals(edit.writingStamp + 1, edit.stamp);
        edit.deferUnavailable(120);
        assertTrue(edit.canRetry(120));
    }

    @Test
    void aRealFailureKeepsItsBackoffWhenTheChunkBecomesAvailable() {
        var edit = new ServerLodEdits.Pending(100);
        edit.writingStamp = edit.stamp;
        edit.deferUnavailable(110);
        edit.retryAfterFailure(220);

        edit.chunkAvailable();
        assertFalse(edit.canRetry(319));
        assertTrue(edit.canRetry(320));
    }

    @Test
    void aTruncatedSavedChunkAwaitsANewSaveOrLoad() {
        var edit = new ServerLodEdits.Pending(100);
        var failure = new CompletionException(new EOFException());
        edit.writingStamp = edit.stamp;

        assertFalse(edit.deferTruncatedRead(failure));
        edit.readingSaved = true;
        assertTrue(edit.deferTruncatedRead(failure));
        assertFalse(edit.canRetry(1500));

        edit.chunkAvailable();
        assertTrue(edit.canRetry(1500));
        assertTrue(edit.deferTruncatedRead(failure));
        assertTrue(edit.canRetry(1501));
    }
}
