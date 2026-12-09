package io.github.yitingzhiqi.trustscf.flink.iot;

import org.apache.flink.streaming.api.functions.windowing.ProcessWindowFunction;
import org.apache.flink.streaming.api.windowing.windows.TimeWindow;
import org.apache.flink.util.Collector;

/** Fires once per (batch, window) when the watermark passes the window end; see {@link BatchAssembler}. */
public class MerkleWindowFunction extends ProcessWindowFunction<TelemetryRecord, MerkleBatch, String, TimeWindow> {

    private static final long serialVersionUID = 1L;

    @Override
    public void process(String batchId, Context context, Iterable<TelemetryRecord> readings,
            Collector<MerkleBatch> out) {
        out.collect(BatchAssembler.assemble(batchId, context.window().getStart(), context.window().getEnd(),
                readings));
    }
}
