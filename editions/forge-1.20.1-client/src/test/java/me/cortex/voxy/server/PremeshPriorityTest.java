package me.cortex.voxy.server;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PremeshPriorityTest {
    @Test
    void playerDimensionPrecedesChunkyAndOldBacklogEvenWhenLastInScanOrder() {
        var priority = new PremeshPriority<>(Set.of("atum"), Set.of("atum", "twilight_forest"));
        var tiers = priority.group(List.of("overworld", "twilight_forest", "nether", "atum"), Function.identity());
        assertEquals(List.of(List.of("atum"), List.of("twilight_forest"), List.of("overworld", "nether")),
                tiers.stream().map(List::copyOf).toList());
    }
}
