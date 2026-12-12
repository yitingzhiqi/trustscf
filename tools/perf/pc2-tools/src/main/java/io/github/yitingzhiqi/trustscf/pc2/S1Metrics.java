package io.github.yitingzhiqi.trustscf.pc2;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

import tools.jackson.databind.node.ObjectNode;

final class S1Metrics {
    static final String QUEUE_FULL = "emqx_dropped_queue_full";
    static final String UNAVAILABLE = "n/a";
    private static final Pattern EMQX_COUNTER = Pattern.compile("\\s*delivery\\.dropped\\.queue_full\\s*:\\s*([0-9]+)\\s*");

    private S1Metrics() {
    }

    static boolean recordDrops(Path round, double minimum) throws IOException {
        var before = queueFullCounter(round.resolveSibling("emqx-metrics-before.txt"));
        var after = queueFullCounter(round.resolveSibling("emqx-metrics-after.txt"));
        var data = Pc2.JSON.readTree(round.toFile());
        var pc2 = (ObjectNode) data.required("pc2");
        var counts = (ObjectNode) pc2.required("counts");
        boolean available = before >= 0 && after >= before;
        if (available) {
            counts.put(QUEUE_FULL, after - before);
        } else {
            counts.put(QUEUE_FULL, UNAVAILABLE);
        }
        var metrics = Pc2.JSON.treeToValue(pc2, Report.Metrics.class);
        Pc2.JSON.writerWithDefaultPrettyPrinter().writeValue(round.toFile(), data);
        Files.writeString(round.resolveSibling(metrics.label() + ".row.md"), Report.row(metrics, minimum)
                + "\n" + QUEUE_FULL + "=" + counts.required(QUEUE_FULL).asString() + "\n");
        return available;
    }

    private static long queueFullCounter(Path snapshot) throws IOException {
        if (!Files.isRegularFile(snapshot)) {
            return -1;
        }
        long value = -1;
        for (String line : Files.readAllLines(snapshot)) {
            var counter = EMQX_COUNTER.matcher(line);
            if (counter.matches()) {
                if (value >= 0) {
                    return -1;
                }
                try {
                    value = Long.parseLong(counter.group(1));
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
        }
        return value;
    }

    static void scrape(String address, Path output) throws IOException, InterruptedException {
        try (var client = HttpTool.client()) {
            var request = HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(5)).GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            var series = response.statusCode() == 200
                    ? response.body().lines().filter(line -> line.startsWith("iot_ingest_")).toList()
                    : List.<String>of();
            Files.write(output, series);
            if (series.isEmpty()) {
                throw new IOException("No iot_ingest_ metrics in Prometheus response, HTTP " + response.statusCode());
            }
        }
    }
}
