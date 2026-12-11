package io.github.yitingzhiqi.trustscf.flink.iot;

import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.flink.metrics.Counter;
import org.apache.flink.metrics.Metric;
import org.apache.flink.metrics.MetricConfig;
import org.apache.flink.metrics.MetricGroup;
import org.apache.flink.metrics.reporter.MetricReporter;
import org.apache.flink.metrics.reporter.MetricReporterFactory;

/** Reads the counters registered by the real window and side-output operators in the MiniCluster. */
public final class TransportEndTestMetrics implements MetricReporterFactory, MetricReporter {

    private static final Map<String, Counter> COUNTERS = new ConcurrentHashMap<>();

    @Override
    public MetricReporter createMetricReporter(Properties properties) {
        return this;
    }

    @Override
    public void open(MetricConfig config) {
    }

    @Override
    public void close() {
    }

    @Override
    public void notifyOfAddedMetric(Metric metric, String name, MetricGroup group) {
        if (metric instanceof Counter counter && (name.equals("windowsClosedByTransportEnd")
                || name.equals("readingsAfterTransportEnd") || name.equals("lateReadings"))) {
            COUNTERS.put(name, counter);
        }
    }

    @Override
    public void notifyOfRemovedMetric(Metric metric, String name, MetricGroup group) {
        // Retain the final counter values after the job finishes.
    }

    static void reset() {
        COUNTERS.clear();
    }

    static long count(String name) {
        return COUNTERS.get(name).getCount();
    }
}
