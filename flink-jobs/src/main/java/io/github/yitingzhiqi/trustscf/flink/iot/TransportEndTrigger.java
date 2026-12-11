package io.github.yitingzhiqi.trustscf.flink.iot;

import org.apache.flink.api.common.state.MapStateDescriptor;
import org.apache.flink.api.common.state.ValueStateDescriptor;
import org.apache.flink.metrics.Counter;
import org.apache.flink.streaming.api.windowing.triggers.Trigger;
import org.apache.flink.streaming.api.windowing.triggers.TriggerResult;
import org.apache.flink.streaming.api.windowing.windows.TimeWindow;

/** Closes immediately when every device observed in this window has ended. */
final class TransportEndTrigger extends Trigger<TelemetryRecord, TimeWindow> {

    private static final long serialVersionUID = 1L;

    private static final MapStateDescriptor<String, Boolean> SEEN =
            new MapStateDescriptor<>("transport-devices-seen", String.class, Boolean.class);
    private static final MapStateDescriptor<String, Boolean> ENDED =
            new MapStateDescriptor<>("transport-devices-ended", String.class, Boolean.class);
    private static final ValueStateDescriptor<Boolean> CLOSED =
            new ValueStateDescriptor<>("window-closed-by-transport-end", Boolean.class);

    private transient Counter windowsClosed;
    private transient Counter readingsAfterEnd;

    @Override
    public TriggerResult onElement(TelemetryRecord reading, long timestamp, TimeWindow window, TriggerContext ctx)
            throws Exception {
        if (windowsClosed == null) {
            windowsClosed = ctx.getMetricGroup().counter("windowsClosedByTransportEnd");
            readingsAfterEnd = ctx.getMetricGroup().counter("readingsAfterTransportEnd");
        }
        var closed = ctx.getPartitionedState(CLOSED);
        boolean realReading = reading.belongsTo(window.getStart(), window.getEnd());
        if (Boolean.TRUE.equals(closed.value())) {
            if (realReading) {
                readingsAfterEnd.inc();
            }
            // WindowOperator has already appended this element to the window buffer.
            return TriggerResult.PURGE;
        }
        var seen = ctx.getPartitionedState(SEEN);
        var ended = ctx.getPartitionedState(ENDED);
        if (realReading) {
            seen.put(reading.deviceId(), true);
        }
        if (reading.transportEnd()) {
            ended.put(reading.deviceId(), true);
        }

        ctx.registerEventTimeTimer(window.maxTimestamp());
        if ((!realReading || ended.contains(reading.deviceId())) && !seen.isEmpty()) {
            for (String device : seen.keys()) {
                if (!ended.contains(device)) {
                    return TriggerResult.CONTINUE;
                }
            }
            closed.update(true);
            windowsClosed.inc();
            return TriggerResult.FIRE_AND_PURGE;
        }
        return TriggerResult.CONTINUE;
    }

    @Override
    public TriggerResult onEventTime(long time, TimeWindow window, TriggerContext ctx) throws Exception {
        if (time != window.maxTimestamp()) {
            return TriggerResult.CONTINUE;
        }
        if (Boolean.TRUE.equals(ctx.getPartitionedState(CLOSED).value())) {
            return TriggerResult.PURGE;
        }
        return ctx.getPartitionedState(SEEN).isEmpty() ? TriggerResult.PURGE : TriggerResult.FIRE;
    }

    @Override
    public TriggerResult onProcessingTime(long time, TimeWindow window, TriggerContext ctx) {
        return TriggerResult.CONTINUE;
    }

    @Override
    public void clear(TimeWindow window, TriggerContext ctx) throws Exception {
        ctx.deleteEventTimeTimer(window.maxTimestamp());
        ctx.getPartitionedState(SEEN).clear();
        ctx.getPartitionedState(ENDED).clear();
        ctx.getPartitionedState(CLOSED).clear();
    }
}
