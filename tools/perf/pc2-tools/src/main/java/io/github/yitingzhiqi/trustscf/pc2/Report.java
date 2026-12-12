package io.github.yitingzhiqi.trustscf.pc2;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.ToDoubleFunction;

final class Report {
    record Metrics(String label, double offered, double achieved, long requests,
                   double p50, double p95, double p99, double max, double errors,
                   long dropped, long maxVus, Map<String, Object> counts) {
        boolean passes(double minimum) {
            return achieved >= minimum && p99 <= 2000 && errors < 0.01
                    && !S1Metrics.UNAVAILABLE.equals(counts.get(S1Metrics.QUEUE_FULL));
        }
    }

    private Report() {
    }

    static boolean write(Path destination, double minimum, List<Path> files) throws IOException {
        if (files.size() != 1 && files.size() != 3) {
            throw new IllegalArgumentException("Expected one smoke round or three baseline rounds");
        }
        var rounds = new ArrayList<Metrics>();
        for (Path file : files) {
            var data = Pc2.JSON.readTree(file.toFile()).required("pc2");
            rounds.add(Pc2.JSON.treeToValue(data, Metrics.class));
        }
        Metrics median = median(rounds);
        boolean covered = rounds.stream().allMatch(round -> ((Number) round.counts().getOrDefault("new_run_success", 1L)).longValue() > 0);
        boolean emqxMeasured = rounds.stream()
                .noneMatch(round -> S1Metrics.UNAVAILABLE.equals(round.counts().get(S1Metrics.QUEUE_FULL)));
        boolean pass = median.passes(minimum) && covered && emqxMeasured;
        var text = new StringBuilder("""
                | step | offered rps | achieved rps | requests | p50 ms | p95 ms | p99 ms | max ms | errors | dropped | max VUs | thresholds |
                |---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
                """);
        for (Metrics round : rounds) {
            text.append(row(round, minimum));
        }
        text.append(row(median, minimum)).append("\n**").append(pass ? "PASS" : "FAIL").append("**.\n\n");
        if (!covered) {
            text.append("S3 coverage failed: a steady round had no successful new batch run.\n\n");
        }
        if (!emqxMeasured) {
            text.append("S1 observation failed: an EMQX queue-full counter delta is unavailable.\n\n");
        }
        for (Metrics round : rounds) {
            text.append("- ").append(round.label()).append(": ");
            text.append(String.join(", ", round.counts().entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .map(entry -> entry.getKey() + "=" + entry.getValue()).toList()));
            text.append('\n');
        }
        Files.writeString(destination, text);
        return pass;
    }

    static String row(Metrics metrics, double minimum) {
        return String.format(Locale.ROOT, "| %s | %.0f | %.3f | %d | %.1f | %.1f | %.1f | %.1f | %.3f%% | %d | %d | %s |%n",
                metrics.label(), metrics.offered(), metrics.achieved(), metrics.requests(), metrics.p50(),
                metrics.p95(), metrics.p99(), metrics.max(), metrics.errors() * 100, metrics.dropped(),
                metrics.maxVus(), metrics.passes(minimum) ? "PASS" : "FAIL");
    }

    static Metrics median(List<Metrics> rounds) {
        return new Metrics("median", middle(rounds, Metrics::offered), middle(rounds, Metrics::achieved),
                (long) middle(rounds, Metrics::requests), middle(rounds, Metrics::p50), middle(rounds, Metrics::p95),
                middle(rounds, Metrics::p99), middle(rounds, Metrics::max), middle(rounds, Metrics::errors),
                (long) middle(rounds, Metrics::dropped), (long) middle(rounds, Metrics::maxVus), Map.of());
    }

    private static double middle(List<Metrics> rounds, ToDoubleFunction<Metrics> value) {
        double[] sorted = rounds.stream().mapToDouble(value).toArray();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }
}
