package me.cortex.voxy.server;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerChunkTicketTest {
    @Test
    void slowTicksDoNotSpendTheEntireTicketBudgetInThirtySeconds() {
        var deadline = new ServerChunkTicket.Deadline(100, 0);

        assertFalse(deadline.expired(400, TimeUnit.SECONDS.toNanos(45)));
        assertFalse(deadline.expired(699, TimeUnit.SECONDS.toNanos(90)));
        assertTrue(deadline.expired(700, TimeUnit.SECONDS.toNanos(91)));
    }

    @Test
    void onlyProgressToANewerStatusRefreshesTheStallBudget() {
        var deadline = new ServerChunkTicket.Deadline(100, 0);
        deadline.progress(650, 1);
        deadline.progress(1000, 1);
        deadline.progress(1100, 0);
        assertFalse(deadline.expired(1249, 0));
        assertTrue(deadline.expired(1250, 0));
    }

    @Test
    void aTicketStillHasAHardLifetime() {
        var deadline = new ServerChunkTicket.Deadline(100, 0);
        deadline.progress(3670, 8);

        assertTrue(deadline.expired(3700, 0));
        assertTrue(deadline.expired(3699, TimeUnit.MINUTES.toNanos(5)));
    }
}
