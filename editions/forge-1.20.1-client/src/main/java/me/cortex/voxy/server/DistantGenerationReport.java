package me.cortex.voxy.server;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/** A tick-thread snapshot grouped by activity, with scheduler priority preserved within each group. */
record DistantGenerationReport(boolean enabled, List<Dimension> dimensions) {
    enum Mode {
        PLAYER("gen:p"), IDLE("gen:d"), CHUNKY("gen:c"), PREMESH("premesh");

        private final String label;

        Mode(String label) {
            this.label = label;
        }
    }

    record Layer(TerrainLayers.Step step, GenerationCoverage.Count progress) {
        Layer merge(Layer other) {
            if (this.step.nextRadius() != other.step.nextRadius()) {
                return this.step.nextRadius() < other.step.nextRadius() ? this : other;
            }
            if (this.progress == null) return other;
            if (other.progress == null) return this;
            return new Layer(this.step, this.progress.plus(other.progress));
        }
    }

    record Dimension(ResourceKey<Level> key, GenerationCoverage.Target target, Layer layer,
                     Map<Mode, Integer> completed, Set<Mode> active) {
        boolean shows(Mode mode) {
            return this.completed.getOrDefault(mode, 0) > 0 || this.active.contains(mode);
        }

        int activityOrder() {
            if (this.shows(Mode.PLAYER) || this.shows(Mode.IDLE) || this.shows(Mode.CHUNKY)) return 0;
            return this.shows(Mode.PREMESH) ? 1 : 2;
        }
    }

    DistantGenerationReport {
        dimensions = dimensions.stream().sorted(Comparator.comparingInt(Dimension::activityOrder)).toList();
    }

    String format(long elapsed, Map<ResourceKey<Level>, GenerationCoverage.Count> coverage, boolean pending) {
        var compact = NumberFormat.getCompactNumberInstance(Locale.US, NumberFormat.Style.SHORT);
        compact.setMaximumFractionDigits(1);
        var names = new HashMap<String, Integer>();
        for (var dimension : this.dimensions) names.merge(shortName(dimension.key()), 1, Integer::sum);

        var total = new GenerationCoverage.Count(0, 0, false);
        boolean hasTargets = false;
        boolean allAvailable = true;
        long generated = 0;
        long reused = 0;
        long completedColumns = 0;
        var completedDimensions = new ArrayList<String>();
        var rows = new StringBuilder();
        for (var dimension : this.dimensions) {
            var count = coverage.get(dimension.key());
            hasTargets |= dimension.target() != null;
            allAvailable &= dimension.target() == null || count != null;
            if (count != null) total = total.plus(count);

            String name = shortName(dimension.key());
            if (names.get(name) > 1) name = dimension.key().location().toString();
            boolean complete = dimension.target() != null && count != null && !count.sampled()
                    && count.total() > 0 && count.covered() == count.total();
            var activity = new StringJoiner(", ", " (", ")").setEmptyValue("");
            long terrainThroughput = 0;
            long premeshThroughput = 0;
            for (var mode : Mode.values()) {
                int completed = dimension.completed().getOrDefault(mode, 0);
                if (mode == Mode.PREMESH) premeshThroughput += completed;
                else terrainThroughput += completed;
                if (!complete && dimension.shows(mode)) {
                    activity.add(mode.label + " " + rate(completed, elapsed));
                }
            }
            reused += premeshThroughput;
            generated += terrainThroughput;
            if (complete) {
                completedColumns += count.covered();
                completedDimensions.add(name);
                continue;
            }

            rows.append("\n- ").append(name);
            var layer = dimension.layer();
            if (layer != null) {
                rows.append(": radius ").append(layer.step().completeRadius());
                if (layer.progress() != null) {
                    var progress = layer.progress();
                    long percentage = progress.total() > 0 ? progress.covered() * 100 / progress.total() : 0;
                    rows.append(" → ").append(layer.step().nextRadius()).append(" (")
                            .append(Math.min(99, percentage)).append("%)");
                }
            } else if (count == null && dimension.target() != null) {
                rows.append(pending ? ": coverage pending" : ": coverage unavailable");
            }

            rows.append(activity);
            if (layer != null && layer.progress() != null) appendEta(rows, layer.progress(), terrainThroughput, elapsed);
            else appendEta(rows, count, premeshThroughput, elapsed);
        }

        var header = new StringBuilder("Voxy Distant Gen ");
        if (!this.enabled) {
            header.append("disabled");
        } else if (hasTargets && allAvailable) {
            header.append(percent(total));
        } else if (hasTargets) {
            header.append(pending ? "coverage pending" : "coverage unavailable");
        } else {
            header.append("idle");
        }
        header.append(", ").append(rate(generated, elapsed));
        if (hasTargets && allAvailable) {
            var numbers = NumberFormat.getIntegerInstance(Locale.US);
            header.append(" (").append(total.sampled() ? "~" : "").append(numbers.format(total.covered()))
                    .append(" / ").append(numbers.format(total.total())).append(" chunks ready)");
        }
        if (reused != 0) header.append(", ").append(compactNumber(reused, compact)).append(" reused");
        if (hasTargets && allAvailable) appendEta(header, total, generated + reused, elapsed);
        header.append(rows);
        if (!completedDimensions.isEmpty()) {
            header.append("\nCompleted ").append(compactNumber(completedColumns, compact))
                    .append(" (").append(completedDimensions.size()).append("): ")
                    .append(String.join(", ", completedDimensions));
        }
        return header.toString();
    }

    private static String shortName(ResourceKey<Level> key) {
        String path = key.location().getPath();
        return path.length() > 4 && path.startsWith("the_") ? path.substring(4) : path;
    }

    private static String percent(GenerationCoverage.Count count) {
        String prefix = count.sampled() ? "~" : "";
        if (count.covered() == count.total()) return prefix + "100%";
        if (count.covered() == 0) return prefix + "0%";
        double percent = count.covered() * 100.0 / count.total();
        if (percent < 0.01) return prefix + "<0.01%";
        if (percent < 1) return prefix + String.format(Locale.ROOT, "%.2f%%", percent);
        long rounded = Math.round(percent);
        return prefix + (rounded < 100 ? rounded + "%"
                : String.format(Locale.ROOT, "%.2f%%", Math.min(99.99, percent)));
    }

    private static String compactNumber(long count, NumberFormat compact) {
        return compact.format(count).replace('K', 'k');
    }

    private static String rate(long chunks, long elapsed) {
        double perSecond = chunks * 1_000_000_000.0 / elapsed;
        return String.format(Locale.ROOT, perSecond > 0 && perSecond < 1 ? "%.2f chunks/s" : "%.0f chunks/s", perSecond);
    }

    private static void appendEta(StringBuilder text, GenerationCoverage.Count count, long throughput, long elapsed) {
        if (count == null || count.covered() >= count.total() || throughput <= 0 || elapsed <= 0) return;
        long seconds = (long) ((count.total() - count.covered()) * (elapsed / 1_000_000_000.0) / throughput);
        text.append(" (");
        if (seconds >= 86_400) text.append(seconds / 86_400).append('d');
        else if (seconds >= 3_600) text.append(seconds / 3_600).append('h');
        else if (seconds >= 60) text.append(seconds / 60).append('m');
        else text.append("<1m");
        text.append(')');
    }
}
