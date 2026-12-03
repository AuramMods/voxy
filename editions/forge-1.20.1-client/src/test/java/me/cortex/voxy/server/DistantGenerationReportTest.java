package me.cortex.voxy.server;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static me.cortex.voxy.server.DistantGenerationReport.Mode.CHUNKY;
import static me.cortex.voxy.server.DistantGenerationReport.Mode.IDLE;
import static me.cortex.voxy.server.DistantGenerationReport.Mode.PLAYER;
import static me.cortex.voxy.server.DistantGenerationReport.Mode.PREMESH;
import static org.junit.jupiter.api.Assertions.assertEquals;

class DistantGenerationReportTest {
    private static final long MINUTE = Duration.ofMinutes(1).toNanos();
    private static final GenerationCoverage.Target TARGET =
            new GenerationCoverage.Target(new GenerationCoverage.Bounds(0, 0, 0, 0), List.of());
    private static ResourceKey<Level> aether;

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        aether = ResourceKey.create(Registries.DIMENSION, new ResourceLocation("aether", "the_aether"));
    }

    @Test
    void keepsSchedulerOrderAndDisplaysEachDimensionsOwnRate() {
        var report = new DistantGenerationReport(true, List.of(
                new DistantGenerationReport.Dimension(aether, TARGET, Map.of(IDLE, 480), Set.of(IDLE)),
                new DistantGenerationReport.Dimension(Level.OVERWORLD, TARGET,
                        Map.of(PLAYER, 180, PREMESH, 12), Set.of(PLAYER, PREMESH)),
                new DistantGenerationReport.Dimension(Level.NETHER, TARGET, Map.of(), Set.of())));
        var coverage = Map.of(
                aether, new GenerationCoverage.Count(15_000, 204_000, false),
                Level.OVERWORLD, new GenerationCoverage.Count(59_000, 82_000, false),
                Level.NETHER, new GenerationCoverage.Count(0, 1_400_000, false));

        assertEquals("""
                Voxy Distant Gen 4%, 11 chunks/s (1.6M chunks left), 12 reused (1d)
                - 7% aether: 189k chunks left (gen:d 8 chunks/s) (6h)
                - 72% overworld: 23k chunks left (gen:p 3 chunks/s, premesh 0.20 chunks/s) (1h)
                - 0% nether: 1.4M chunks left""", report.format(MINUTE, coverage, false));
    }

    @Test
    void reportsPremeshInOneDimensionAndChunkyInAnotherWithoutInflatingGenerationRate() {
        var report = new DistantGenerationReport(true, List.of(
                new DistantGenerationReport.Dimension(Level.NETHER, TARGET, Map.of(), Set.of()),
                new DistantGenerationReport.Dimension(aether, TARGET, Map.of(PREMESH, 1320), Set.of()),
                new DistantGenerationReport.Dimension(Level.OVERWORLD, TARGET, Map.of(CHUNKY, 7380), Set.of(PREMESH))));
        var coverage = Map.of(aether, new GenerationCoverage.Count(720, 1_000, false),
                Level.OVERWORLD, new GenerationCoverage.Count(230, 1_000, false),
                Level.NETHER, new GenerationCoverage.Count(1_000, 1_000, false));

        assertEquals("""
                Voxy Distant Gen 65%, 123 chunks/s (1.1k chunks left), 1.3k reused (<1m)
                - 23% overworld: 770 chunks left (gen:c 123 chunks/s, premesh 0 chunks/s) (<1m)
                - 72% aether: 280 chunks left (premesh 22 chunks/s) (<1m)
                Completed 1k (1): nether""", report.format(MINUTE, coverage, false));
    }

    @Test
    void allCompletedDimensionsShareOneFooterWithoutChangingHeaderTotals() {
        var report = new DistantGenerationReport(true, List.of(
                new DistantGenerationReport.Dimension(Level.OVERWORLD, TARGET, Map.of(CHUNKY, 120), Set.of()),
                new DistantGenerationReport.Dimension(aether, TARGET, Map.of(PREMESH, 30), Set.of()),
                new DistantGenerationReport.Dimension(Level.NETHER, TARGET, Map.of(), Set.of())));
        var coverage = Map.of(Level.OVERWORLD, new GenerationCoverage.Count(200_000, 200_000, false),
                aether, new GenerationCoverage.Count(100_000, 100_000, false),
                Level.NETHER, new GenerationCoverage.Count(95_000, 95_000, false));

        assertEquals("""
                Voxy Distant Gen 100%, 2 chunks/s (0 chunks left), 30 reused
                Completed 395k (3): overworld, aether, nether""", report.format(MINUTE, coverage, false));
    }

    @Test
    void keepsSampledAndUnavailableCoverageOutOfTheCompletedFooter() {
        var report = new DistantGenerationReport(true, List.of(
                new DistantGenerationReport.Dimension(aether, TARGET, Map.of(), Set.of()),
                new DistantGenerationReport.Dimension(Level.OVERWORLD, TARGET, Map.of(), Set.of()),
                new DistantGenerationReport.Dimension(Level.NETHER, TARGET, Map.of(), Set.of())));
        var coverage = Map.of(aether, new GenerationCoverage.Count(2_000_000, 2_000_000, true),
                Level.OVERWORLD, new GenerationCoverage.Count(1_000, 1_000, false));

        assertEquals("""
                Voxy Distant Gen coverage unavailable, 0 chunks/s
                - ~100% aether: ~0 chunks left
                - nether: coverage unavailable
                Completed 1k (1): overworld""", report.format(MINUTE, coverage, false));
    }

    @Test
    void showsBothModesAcrossASwitchAndMarksSampledCoverage() {
        var report = new DistantGenerationReport(true, List.of(
                new DistantGenerationReport.Dimension(aether, TARGET, Map.of(PLAYER, 10), Set.of(IDLE, PREMESH))));
        assertEquals("""
                Voxy Distant Gen ~99.99%, 0.17 chunks/s (~1 chunk left) (<1m)
                - ~99.99% aether: ~1 chunk left (gen:p 0.17 chunks/s, gen:d 0 chunks/s, premesh 0 chunks/s) (<1m)""",
                report.format(MINUTE, Map.of(aether, new GenerationCoverage.Count(99_999, 100_000, true)), false));
        assertEquals("""
                Voxy Distant Gen coverage pending, 0.17 chunks/s
                - aether: coverage pending (gen:p 0.17 chunks/s, gen:d 0 chunks/s, premesh 0 chunks/s)""",
                report.format(MINUTE, Map.of(), true));
    }

    @Test
    void estimatesRemainingTimeEvenWhenOnlyPremeshMakesProgress() {
        var report = new DistantGenerationReport(true, List.of(
                new DistantGenerationReport.Dimension(aether, TARGET, Map.of(PREMESH, 60), Set.of(PREMESH)),
                new DistantGenerationReport.Dimension(Level.NETHER, TARGET, Map.of(), Set.of(PREMESH))));
        var coverage = Map.of(aether, new GenerationCoverage.Count(0, 120, false),
                Level.NETHER, new GenerationCoverage.Count(0, 518_400, false));
        assertEquals("""
                Voxy Distant Gen 0%, 0 chunks/s (518.5k chunks left), 60 reused (6d)
                - 0% aether: 120 chunks left (premesh 1 chunks/s) (2m)
                - 0% nether: 518.4k chunks left (premesh 0 chunks/s)""", report.format(MINUTE, coverage, false));
    }
}
