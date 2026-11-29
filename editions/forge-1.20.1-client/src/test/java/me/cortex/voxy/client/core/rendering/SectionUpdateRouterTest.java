package me.cortex.voxy.client.core.rendering;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static me.cortex.voxy.common.world.WorldEngine.UPDATE_TYPE_BLOCK_BIT;
import static me.cortex.voxy.common.world.WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT;
import static org.junit.jupiter.api.Assertions.*;

class SectionUpdateRouterTest {
    @Test
    void remeshEventsInvalidateOnlyWatchedMeshInputs() {
        var router = new SectionUpdateRouter();
        var builds = new ArrayList<Long>();
        router.setCallbacks(builds::add, builds::add, ignored -> {});
        router.watch(64L, UPDATE_TYPE_BLOCK_BIT);
        router.watch(128L, UPDATE_TYPE_BLOCK_BIT);
        router.watch(192L, UPDATE_TYPE_CHILD_EXISTENCE_BIT);
        long oldRevision = router.meshRevision(64L);
        long unrelatedRevision = router.meshRevision(128L);

        router.triggerRemesh(64L);
        router.triggerRemesh(192L);

        assertTrue(router.meshRevision(64L) > oldRevision);
        assertEquals(unrelatedRevision, router.meshRevision(128L));
        assertEquals(0, router.meshRevision(192L));
        assertEquals(List.of(64L, 128L, 64L), builds);
    }

    @Test
    void aPreviousWatchCannotPublishIntoAReopenedSection() {
        var router = new SectionUpdateRouter();
        router.setCallbacks(ignored -> {}, ignored -> {}, ignored -> {});
        long section = 64L;
        router.watch(section, UPDATE_TYPE_BLOCK_BIT | UPDATE_TYPE_CHILD_EXISTENCE_BIT);
        long oldRevision = router.meshRevision(section);
        assertFalse(router.unwatch(section, UPDATE_TYPE_BLOCK_BIT));
        assertEquals(0, router.meshRevision(section));
        router.watch(section, UPDATE_TYPE_BLOCK_BIT);
        assertTrue(router.meshRevision(section) > oldRevision);
    }
}
