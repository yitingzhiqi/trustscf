package io.github.yitingzhiqi.trustscf.pc2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Pc2Test {
    @Test
    void stubReturnsOpenAiShapesAndAppliesDelay() throws Exception {
        var server = Stub.start(0, () -> 220);
        try (var client = HttpClient.newHttpClient()) {
            for (String endpoint : List.of("chat/completions", "embeddings")) {
                var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                                + server.getAddress().getPort() + "/" + endpoint))
                        .POST(HttpRequest.BodyPublishers.ofString("{\"model\":\"test\"}")).build();
                long start = System.nanoTime();
                var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() >= 220);
                assertEquals(200, response.statusCode());
                assertEquals("application/json", response.headers().firstValue("Content-Type").orElseThrow());
                var body = Pc2.JSON.readTree(response.body());
                assertEquals("test", body.required("model").asString());
                if (endpoint.startsWith("chat")) {
                    assertEquals(7, body.required("usage").required("total_tokens").asInt());
                    assertEquals("assistant", body.required("choices").get(0).required("message").required("role").asString());
                } else {
                    assertEquals(3, body.required("usage").required("total_tokens").asInt());
                    assertEquals(3, body.required("data").get(0).required("embedding").size());
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void probeDeduplicatesAndMeasuresOnlyAppendTimesWithinDeadline() {
        var sample = new Probe.Sample(1000, 2000, 1000);
        sample.observe("before", 999, 1000);
        sample.observe("after", 2001, 2005);
        sample.observe("late", 1800, 31801);
        sample.observe("negative", 2000, 1999);
        sample.observe("a", 1000, 1010);
        sample.observe("a", 1000, 1070);
        sample.observe("b", 1300, 1320);
        sample.observe("c", 2000, 32000);

        var result = sample.metrics("round-1", 5, 4, 1, 5);
        assertEquals(1.5, result.achieved());
        assertEquals(20, result.p50());
        assertEquals(30000, result.p95());
        assertEquals(30000, result.p99());
        assertEquals(30000, result.max());
        assertEquals(0.40, result.errors());
        assertEquals(1L, result.counts().get("lost"));
        assertEquals(1L, result.counts().get("duplicates"));
    }

    @Test
    void probeThroughputUsesReadingTimestampsAndReportingInterval() {
        var sample = new Probe.Sample(1000, 20_000, 500);
        assertEquals(0, sample.metrics("round-1", 2, 0, 0, 3).achieved());

        sample.observe("last", 6000, 6010);
        assertEquals(2, sample.metrics("round-1", 2, 1, 0, 3).achieved());

        sample.observe("first", 5000, 5020);
        sample.observe("middle", 5500, 5510);
        sample.observe("too-late", 19_000, 49_001);

        assertEquals(1500, sample.throughputDurationMs());
        assertEquals(2, sample.metrics("round-1", 2, 4, 0, 4).achieved());
    }

    @Test
    void summaryUsesIndependentMediansAndStrictErrorBoundary(@TempDir Path output) throws Exception {
        var highLatency = metrics(100, 2100, 0.005);
        var lowThroughput = metrics(98, 2000, 0.001);
        var highErrors = metrics(99, 1000, 0.01);
        var median = Report.median(List.of(highLatency, lowThroughput, highErrors));
        assertEquals(99, median.achieved());
        assertEquals(2000, median.p99());
        assertEquals(0.005, median.errors());
        assertTrue(median.passes(99));
        assertFalse(highErrors.passes(99));
        assertFalse(lowThroughput.passes(99));
        assertFalse(highLatency.passes(99));

        var input = output.resolve("round.json");
        Pc2.JSON.writeValue(input.toFile(), Map.of("pc2", highErrors));
        var result = output.resolve("summary.md");
        assertFalse(Report.write(result, 99, List.of(input)));
        assertTrue(Files.readString(result).contains("**FAIL**."));
    }

    @Test
    void s1ReportsQueueFullDeltaAndFailsWhenTheCounterIsUnavailable(@TempDir Path output) throws Exception {
        var round = output.resolve("round.json");
        Pc2.JSON.writeValue(round.toFile(), Map.of("pc2", metrics(100, 200, 0)));
        Files.writeString(output.resolve("emqx-metrics-before.txt"),
                "delivery.dropped.queue_full   : 10\ndelivery.dropped : 12\n");
        var after = output.resolve("emqx-metrics-after.txt");
        Files.writeString(after, "delivery.dropped.queue_full : 17\n");

        assertTrue(S1Metrics.recordDrops(round, 99));
        assertEquals(7, Pc2.JSON.readTree(round.toFile()).required("pc2").required("counts")
                .required("emqx_dropped_queue_full").asInt());
        var row = output.resolve("round.row.md");
        var summary = output.resolve("summary.md");
        assertTrue(Files.readString(row).contains("emqx_dropped_queue_full=7"));
        assertTrue(Report.write(summary, 99, List.of(round)));
        assertTrue(Files.readString(summary).contains("emqx_dropped_queue_full=7"));

        for (String invalid : List.of("delivery.dropped : 17\n", "delivery.dropped.queue_full : 0\n")) {
            Files.writeString(after, invalid);
            assertFalse(S1Metrics.recordDrops(round, 99));
            assertEquals("n/a", Pc2.JSON.readTree(round.toFile()).required("pc2").required("counts")
                    .required("emqx_dropped_queue_full").asString());
            assertTrue(Files.readString(row).contains("| FAIL |"));
            assertTrue(Files.readString(row).contains("emqx_dropped_queue_full=n/a"));
            assertFalse(Report.write(summary, 99, List.of(round)));
            assertTrue(Files.readString(summary).contains("emqx_dropped_queue_full=n/a"));
        }
    }

    @Test
    void coordinatorConsumesBackupsOnceAndReleasesOnlyCompleteBatches() {
        var coordinator = new Coordinator();
        coordinator.apply(Pc2.JSON.readTree("""
                {"action":"save","queues":{"backup-shipment":"order-1"}}
                """));
        var next = Pc2.JSON.readTree("""
                {"action":"scf-write","key":"shipment","replay":false}
                """);
        assertEquals("order-1", coordinator.apply(next).required("value").asString());
        assertFalse(coordinator.apply(next).has("value"));

        var completeDocument = Pc2.JSON.readTree("""
                {"action":"save","completedBatch":"batch-1"}
                """);
        var nextRun = Pc2.JSON.readTree("""
                {"action":"recon-run"}
                """);
        for (int i = 0; i < 79; i++) {
            coordinator.apply(completeDocument);
        }
        assertFalse(coordinator.apply(nextRun).has("value"));
        coordinator.apply(completeDocument);
        assertEquals("batch-1", coordinator.apply(nextRun).required("value").asString());
        assertFalse(coordinator.apply(nextRun).has("value"));
    }

    private static Report.Metrics metrics(double throughput, double p99, double errors) {
        return new Report.Metrics("round", 100, throughput, 60000, 10, 20, p99, 2200,
                errors, 0, 100, Map.of("success", 59900L));
    }
}
