package io.github.yitingzhiqi.trustscf.pc2;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.record.TimestampType;
import org.apache.kafka.common.serialization.StringDeserializer;

final class Probe {
    private static final long DEADLINE_MS = 30_000;

    private Probe() {
    }

    static void run(String[] args) throws Exception {
        String brokers = args[1];
        String topic = args[2];
        String batchPrefix = args[3];
        long start = Long.parseLong(args[4]);
        long end = Long.parseLong(args[5]);
        long published = Long.parseLong(args[6]);
        long failed = Long.parseLong(args[7]);
        long planned = Long.parseLong(args[8]);
        double offered = Double.parseDouble(args[9]);
        long intervalMs = Long.parseLong(args[10]);
        String label = args[11];
        Path output = Path.of(args[12]);
        if (end <= start || intervalMs <= 0 || planned <= 0 || published < 0 || failed < 0) {
            throw new IllegalArgumentException("Invalid simulator window, interval or counters");
        }
        var sample = new Sample(start, end, intervalMs);
        try (var consumer = new KafkaConsumer<String, String>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, brokers,
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 15_000,
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class))) {
            var partitions = consumer.partitionsFor(topic).stream()
                    .map(info -> new TopicPartition(info.topic(), info.partition())).toList();
            if (partitions.isEmpty()) {
                throw new IllegalStateException("Kafka topic has no partitions: " + topic);
            }
            consumer.assign(partitions);
            var last = consumer.endOffsets(partitions);
            var first = consumer.offsetsForTimes(partitions.stream().collect(
                    Collectors.toMap(partition -> partition, partition -> start)));
            for (TopicPartition partition : partitions) {
                var offset = first.get(partition);
                consumer.seek(partition, offset == null ? last.get(partition) : offset.offset());
            }

            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (partitions.stream().anyMatch(partition -> consumer.position(partition) < last.get(partition))) {
                if (System.nanoTime() >= deadline) {
                    throw new IllegalStateException("Timed out reading Kafka offset snapshot");
                }
                for (var record : consumer.poll(Duration.ofMillis(500))) {
                    if (record.offset() >= last.get(new TopicPartition(topic, record.partition()))) {
                        continue;
                    }
                    if (record.timestampType() != TimestampType.LOG_APPEND_TIME) {
                        throw new IllegalStateException("Kafka topic must use LogAppendTime");
                    }
                    var event = Pc2.JSON.readTree(record.value());
                    var reading = event.required("reading");
                    if (reading.required("batchId").asString().startsWith(batchPrefix + "-")) {
                        sample.observe(event.required("eventId").asString(),
                                Instant.parse(reading.required("ts").asString()).toEpochMilli(), record.timestamp());
                    }
                }
            }
        }

        var metrics = sample.metrics(label, offered, published, failed, planned);
        var data = Pc2.JSON.createObjectNode();
        data.set("pc2", Pc2.JSON.valueToTree(metrics));
        var rawMetrics = data.putObject("metrics");
        rawMetrics.putObject("pc2_latency").putObject("values")
                .put("med", metrics.p50()).put("p(95)", metrics.p95())
                .put("p(99)", metrics.p99()).put("max", metrics.max());
        rawMetrics.putObject("pc2_successes").putObject("values")
                .put("count", metrics.requests()).put("rate", metrics.achieved());
        rawMetrics.putObject("pc2_attempts").putObject("values").put("count", published + failed);
        rawMetrics.putObject("pc2_failures").putObject("values").put("count", published + failed - metrics.requests());
        rawMetrics.putObject("dropped_iterations").putObject("values").put("count", 0);
        rawMetrics.putObject("vus_max").putObject("values").put("max", 0);
        data.putObject("state").put("testRunDurationMs", end - start)
                .put("windowStartMs", start).put("windowEndMs", end).put("deliveryTimeoutMs", DEADLINE_MS)
                .put("throughputDurationMs", sample.throughputDurationMs());
        Pc2.JSON.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), data);
        Files.writeString(output.resolveSibling(label + ".row.md"), Report.row(metrics, offered * 0.99));
    }

    static final class Sample {
        private final long start;
        private final long end;
        private final long intervalMs;
        private final Set<String> ids = new HashSet<>();
        private final List<Long> latencies = new ArrayList<>();
        private long duplicates;
        private long firstPublished = Long.MAX_VALUE;
        private long lastPublished = Long.MIN_VALUE;

        Sample(long start, long end, long intervalMs) {
            this.start = start;
            this.end = end;
            this.intervalMs = intervalMs;
        }

        void observe(String id, long published, long appended) {
            long latency = appended - published;
            if (published < start || published > end || latency < 0 || latency > DEADLINE_MS) {
                return;
            }
            if (ids.add(id)) {
                latencies.add(latency);
                firstPublished = Math.min(firstPublished, published);
                lastPublished = Math.max(lastPublished, published);
            } else {
                duplicates++;
            }
        }

        Report.Metrics metrics(String label, double offered, long published, long failed, long planned) {
            Collections.sort(latencies);
            long arrived = latencies.size();
            long errors = published + failed - arrived;
            if (errors < 0) {
                throw new IllegalStateException("Kafka unique arrivals exceed simulator publish attempts");
            }
            long lost = Math.max(0, published - arrived);
            double achieved = arrived == 0 ? 0 : arrived * 1000.0 / throughputDurationMs();
            return new Report.Metrics(label, offered, achieved, arrived,
                    percentile(0.50), percentile(0.95), percentile(0.99), percentile(1),
                    errors / (double) planned, 0, 0,
                    Map.of("planned", planned, "published", published, "arrived", arrived,
                            "publish_failed", failed, "lost", lost, "duplicates", duplicates));
        }

        long throughputDurationMs() {
            return ids.isEmpty() ? 0 : lastPublished - firstPublished + intervalMs;
        }

        private long percentile(double fraction) {
            return latencies.isEmpty() ? 0 : latencies.get((int) Math.ceil(latencies.size() * fraction) - 1);
        }
    }
}
