package io.github.yitingzhiqi.trustscf.flink.iot;

import java.util.ArrayList;
import org.apache.flink.streaming.api.functions.windowing.ProcessWindowFunction;
import org.apache.flink.streaming.api.windowing.windows.TimeWindow;
import org.apache.flink.util.Collector;

/** Assembles only readings that belong to this event-time window. */
public class MerkleWindowFunction extends ProcessWindowFunction<TelemetryRecord, MerkleBatch, String, TimeWindow> {

    private static final long serialVersionUID = 1L;

    @Override
    public void process(String batchId, Context context, Iterable<TelemetryRecord> readings,
            Collector<MerkleBatch> out) {
        long start = context.window().getStart();
        long end = context.window().getEnd();
        var leaves = new ArrayList<TelemetryRecord>();
        for (var reading : readings) {
            if (reading.belongsTo(start, end)) {
                leaves.add(reading);
            }
        }
        if (!leaves.isEmpty()) {
            out.collect(BatchAssembler.assemble(batchId, start, end, leaves));
        }
    }
}
