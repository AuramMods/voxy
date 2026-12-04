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

    private static DistantGenerationReport.Layer at(int radius) {
        return new DistantGenerationReport.Layer(new TerrainLayers.Step(radius, radius * 2), null);
    }

    private static DistantGenerationReport.Layer raising(int from, int to, int done, int total) {
        return new DistantGenerationReport.Layer(new TerrainLayers.Step(from, to),
                new GenerationCoverage.Count(done, total, false));
    }

    @Test
    void keepsSchedulerOrderAndDisplaysEachDimensionsOwnRate() {
        var report = new DistantGenerationReport(true, List.of(
                new DistantGenerationReport.Dimension(aether, TARGET, raising(32, 64, 6_800, 10_000), Map.of(IDLE, 480), Set.of(IDLE)),
                new DistantGenerationReport.Dimension(Level.OVERWORLD, TARGET, raising(32, 64, 7_000, 10_000),
                        Map.of(PLAYER, 180, PREMESH, 12), Set.of(PLAYER, PREMESH)),
                new DistantGenerationReport.Dimension(Level.NETHER, TARGET, at(32), Map.of(), Set.of())));
        var coverage = Map.of(
                aether, new GenerationCoverage.Count(15_000, 204_000, false),
                Level.OVERWORLD, new GenerationCoverage.Count(59_000, 82_000, false),
                Level.NETHER, new GenerationCoverage.Count(0, 1_400_000, false));

        assertEquals("""
                Voxy Distant Gen 4%, 11 chunks/s (74,000 / 1,686,000 chunks ready), 12 reused (1d)
                - aether: radius 32 → 64 (68%) (gen:d 8 chunks/s) (6m)
                - overworld: radius 32 → 64 (70%) (gen:p 3 chunks/s, premesh 0.20 chunks/s) (16m)
                - nether: radius 32""", report.format(MINUTE, coverage, false));
    }

    @Test
    void reportsPremeshInOneDimensionAndChunkyInAnotherWithoutInflatingGenerationRate() {
        var report = new DistantGenerationReport(true, List.of(
                new DistantGenerationReport.Dimension(Level.NETHER, TARGET, at(64), Map.of(), Set.of()),
                new DistantGenerationReport.Dimension(aether, TARGET, at(64), Map.of(PREMESH, 1320), Set.of()),
                new DistantGenerationReport.Dimension(Level.OVERWORLD, TARGET, raising(32, 64, 230, 1_000),
                        Map.of(CHUNKY, 7380), Set.of(PREMESH))));
        var coverage = Map.of(aether, new GenerationCoverage.Count(720, 1_000, false),
                Level.OVERWORLD, new GenerationCoverage.Count(230, 1_000, false),
                Level.NETHER, new GenerationCoverage.Count(1_000, 1_000, false));

        assertEquals("""
                Voxy Distant Gen 65%, 123 chunks/s (1,950 / 3,000 chunks ready), 1.3k reused (<1m)
                - overworld: radius 32 → 64 (23%) (gen:c 123 chunks/s, premesh 0 chunks/s) (<1m)
                - aether: radius 64 (premesh 22 chunks/s) (<1m)
                Completed 1k (1): nether""", report.format(MINUTE, coverage, false));
    }

    @Test
    void allCompletedDimensionsShareOneFooterWithoutChangingHeaderTotals() {
        var report = new DistantGenerationReport(true, List.of(
                new DistantGenerationReport.Dimension(Level.OVERWORLD, TARGET, at(64), Map.of(CHUNKY, 120), Set.of()),
                new DistantGenerationReport.Dimension(aether, TARGET, at(64), Map.of(PREMESH, 30), Set.of()),
                new DistantGenerationReport.Dimension(Level.NETHER, TARGET, at(64), Map.of(), Set.of())));
        var coverage = Map.of(Level.OVERWORLD, new GenerationCoverage.Count(200_000, 200_000, false),
                aether, new GenerationCoverage.Count(100_000, 100_000, false),
                Level.NETHER, new GenerationCoverage.Count(95_000, 95_000, false));

        assertEquals("""
                Voxy Distant Gen 100%, 2 chunks/s (395,000 / 395,000 chunks ready), 30 reused
                Completed 395k (3): overworld, aether, nether""", report.format(MINUTE, coverage, false));
    }

    @Test
    void keepsSampledAndUnavailableCoverageOutOfTheCompletedFooter() {
        var report = new DistantGenerationReport(true, List.of(
                new DistantGenerationReport.Dimension(aether, TARGET, at(64), Map.of(), Set.of()),
                new DistantGenerationReport.Dimension(Level.OVERWORLD, TARGET, at(64), Map.of(), Set.of()),
                new DistantGenerationReport.Dimension(Level.NETHER, TARGET, at(32), Map.of(), Set.of())));
        var coverage = Map.of(aether, new GenerationCoverage.Count(2_000_000, 2_000_000, true),
                Level.OVERWORLD, new GenerationCoverage.Count(1_000, 1_000, false));

        assertEquals("""
                Voxy Distant Gen coverage unavailable, 0 chunks/s
                - aether: radius 64
                - nether: radius 32
                Completed 1k (1): overworld""", report.format(MINUTE, coverage, false));
    }

    @Test
    void showsBothModesAcrossASwitchAndMarksSampledCoverage() {
        var report = new DistantGenerationReport(true, List.of(
                new DistantGenerationReport.Dimension(aether, TARGET, raising(32, 64, 100, 101),
                        Map.of(PLAYER, 10), Set.of(IDLE, PREMESH))));
        assertEquals("""
                Voxy Distant Gen ~99.99%, 0.17 chunks/s (~99,999 / 100,000 chunks ready) (<1m)
                - aether: radius 32 → 64 (99%) (gen:p 0.17 chunks/s, gen:d 0 chunks/s, premesh 0 chunks/s) (<1m)""",
                report.format(MINUTE, Map.of(aether, new GenerationCoverage.Count(99_999, 100_000, true)), false));
        assertEquals("""
                Voxy Distant Gen coverage pending, 0.17 chunks/s
                - aether: radius 32 → 64 (99%) (gen:p 0.17 chunks/s, gen:d 0 chunks/s, premesh 0 chunks/s) (<1m)""",
                report.format(MINUTE, Map.of(), true));
    }

    @Test
    void estimatesRemainingTimeEvenWhenOnlyPremeshMakesProgress() {
        var report = new DistantGenerationReport(true, List.of(
                new DistantGenerationReport.Dimension(aether, TARGET, at(64), Map.of(PREMESH, 60), Set.of(PREMESH)),
                new DistantGenerationReport.Dimension(Level.NETHER, TARGET, at(64), Map.of(), Set.of(PREMESH))));
        var coverage = Map.of(aether, new GenerationCoverage.Count(0, 120, false),
                Level.NETHER, new GenerationCoverage.Count(0, 518_400, false));
        assertEquals("""
                Voxy Distant Gen 0%, 0 chunks/s (0 / 518,520 chunks ready), 60 reused (6d)
                - aether: radius 64 (premesh 1 chunks/s) (2m)
                - nether: radius 64 (premesh 0 chunks/s)""", report.format(MINUTE, coverage, false));
    }
}
