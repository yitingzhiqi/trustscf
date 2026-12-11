package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import org.apache.flink.api.common.state.MapState;
import org.apache.flink.api.common.state.State;
import org.apache.flink.api.common.state.StateDescriptor;
import org.apache.flink.api.common.state.ValueState;
import org.apache.flink.metrics.MetricGroup;
import org.apache.flink.metrics.groups.UnregisteredMetricsGroup;
import org.apache.flink.streaming.api.windowing.triggers.Trigger;
import org.apache.flink.streaming.api.windowing.triggers.TriggerResult;
import org.apache.flink.streaming.api.windowing.windows.TimeWindow;
import org.junit.jupiter.api.Test;

class TransportEndTriggerTest {

    @Test
    void clearRemovesAllWindowStateAndTheEventTimeTimer() throws Exception {
        Instant start = Instant.parse("2026-12-09T08:00:00Z");
        TimeWindow window = new TimeWindow(start.toEpochMilli(), start.plusSeconds(600).toEpochMilli());
        var ctx = new TestContext();
        var trigger = new TransportEndTrigger();
        var reading = Readings.record("DEV-A", "BATCH-END", 1, start, 4.0);
        var end = TelemetryEnvelopeParser.parse(Readings.envelope(
                Readings.endPayload("DEV-A", "BATCH-END", 2, start.plusSeconds(1), 4.1))).orElseThrow();

        assertThat(trigger.onElement(reading, reading.eventTime(), window, ctx)).isEqualTo(TriggerResult.CONTINUE);
        assertThat(trigger.onElement(end, end.eventTime(), window, ctx)).isEqualTo(TriggerResult.FIRE_AND_PURGE);
        assertThat(ctx.maps.values()).hasSize(2).allSatisfy(state -> assertThat(state.isEmpty()).isFalse());
        assertThat(ctx.flags.values()).singleElement().satisfies(state -> assertThat(state.value()).isTrue());
        assertThat(ctx.eventTimers).containsExactly(window.maxTimestamp());
        assertThat(trigger.onEventTime(window.maxTimestamp(), window, ctx)).isEqualTo(TriggerResult.PURGE);

        trigger.clear(window, ctx);

        assertThat(ctx.maps.values()).allSatisfy(state -> assertThat(state.isEmpty()).isTrue());
        assertThat(ctx.flags.values()).allSatisfy(state -> assertThat(state.value()).isNull());
        assertThat(ctx.eventTimers).isEmpty();
        assertThat(trigger.onElement(reading, reading.eventTime(), window, ctx)).isEqualTo(TriggerResult.CONTINUE);
    }

    private static final class TestContext implements Trigger.TriggerContext {

        final Map<String, DeviceMap> maps = new HashMap<>();
        final Map<String, ClosedFlag> flags = new HashMap<>();
        final Set<Long> eventTimers = new HashSet<>();
        private final MetricGroup metrics = new UnregisteredMetricsGroup();

        @Override
        @SuppressWarnings("unchecked") // These descriptors select the corresponding state type.
        public <S extends State> S getPartitionedState(StateDescriptor<S, ?> descriptor) {
            return (S) switch (descriptor.getType()) {
                case MAP -> maps.computeIfAbsent(descriptor.getName(), name -> new DeviceMap());
                case VALUE -> flags.computeIfAbsent(descriptor.getName(), name -> new ClosedFlag());
                default -> throw new AssertionError("Unexpected state: " + descriptor);
            };
        }

        @Override
        public MetricGroup getMetricGroup() {
            return metrics;
        }

        @Override
        public long getCurrentProcessingTime() {
            return 0;
        }

        @Override
        public long getCurrentWatermark() {
            return Long.MIN_VALUE;
        }

        @Override
        public void registerProcessingTimeTimer(long time) {
            throw new AssertionError("Unexpected processing-time timer");
        }

        @Override
        public void deleteProcessingTimeTimer(long time) {
            throw new AssertionError("Unexpected processing-time timer");
        }

        @Override
        public void registerEventTimeTimer(long time) {
            eventTimers.add(time);
        }

        @Override
        public void deleteEventTimeTimer(long time) {
            eventTimers.remove(time);
        }
    }

    private static final class ClosedFlag implements ValueState<Boolean> {
        private Boolean value;

        @Override
        public Boolean value() {
            return value;
        }

        @Override
        public void update(Boolean next) {
            value = next;
        }

        @Override
        public void clear() {
            value = null;
        }
    }

    private static final class DeviceMap implements MapState<String, Boolean> {
        private final Map<String, Boolean> entries = new HashMap<>();

        @Override
        public Boolean get(String key) {
            return entries.get(key);
        }

        @Override
        public void put(String key, Boolean value) {
            entries.put(key, value);
        }

        @Override
        public void putAll(Map<String, Boolean> values) {
            entries.putAll(values);
        }

        @Override
        public void remove(String key) {
            entries.remove(key);
        }

        @Override
        public boolean contains(String key) {
            return entries.containsKey(key);
        }

        @Override
        public Iterable<Map.Entry<String, Boolean>> entries() {
            return entries.entrySet();
        }

        @Override
        public Iterable<String> keys() {
            return entries.keySet();
        }

        @Override
        public Iterable<Boolean> values() {
            return entries.values();
        }

        @Override
        public Iterator<Map.Entry<String, Boolean>> iterator() {
            return entries.entrySet().iterator();
        }

        @Override
        public boolean isEmpty() {
            return entries.isEmpty();
        }

        @Override
        public void clear() {
            entries.clear();
        }
    }
}
