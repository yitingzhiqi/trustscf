package io.github.yitingzhiqi.trustscf.flink.iot;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.apache.flink.api.common.ExecutionConfig;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.streaming.api.windowing.assigners.TumblingEventTimeWindows;
import org.apache.flink.streaming.api.windowing.assigners.WindowAssigner;
import org.apache.flink.streaming.api.windowing.triggers.Trigger;
import org.apache.flink.streaming.api.windowing.windows.TimeWindow;

/** Assigns end signals to preceding tumbling windows that the watermark may still hold open. */
final class TransportEndWindows extends WindowAssigner<TelemetryRecord, TimeWindow> {

    private static final long serialVersionUID = 1L;

    private final TumblingEventTimeWindows tumbling;
    private final long sizeMillis;
    private final long outOfOrdernessMillis;

    TransportEndWindows(Duration size, Duration outOfOrderness) {
        tumbling = TumblingEventTimeWindows.of(size);
        sizeMillis = size.toMillis();
        outOfOrdernessMillis = outOfOrderness.toMillis();
    }

    @Override
    public Collection<TimeWindow> assignWindows(TelemetryRecord reading, long timestamp, WindowAssignerContext ctx) {
        TimeWindow own = tumbling.assignWindows(reading, timestamp, ctx).iterator().next();
        long earliest = timestamp - outOfOrdernessMillis;
        if (!reading.transportEnd() || outOfOrdernessMillis == 0 || earliest >= own.getStart()) {
            return List.of(own);
        }
        var windows = new ArrayList<TimeWindow>();
        windows.add(own);
        for (long end = own.getStart(); end > earliest; end -= sizeMillis) {
            windows.add(new TimeWindow(end - sizeMillis, end));
        }
        return windows;
    }

    @Override
    public Trigger<TelemetryRecord, TimeWindow> getDefaultTrigger() {
        return new TransportEndTrigger();
    }

    @Override
    public TypeSerializer<TimeWindow> getWindowSerializer(ExecutionConfig config) {
        return tumbling.getWindowSerializer(config);
    }

    @Override
    public boolean isEventTime() {
        return true;
    }
}
