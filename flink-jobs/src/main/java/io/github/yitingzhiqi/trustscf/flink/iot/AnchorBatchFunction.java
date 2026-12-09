package io.github.yitingzhiqi.trustscf.flink.iot;

import java.util.EnumMap;
import java.util.Map;
import org.apache.flink.api.common.functions.OpenContext;
import org.apache.flink.api.common.functions.RichMapFunction;
import org.apache.flink.metrics.Counter;
import org.apache.flink.metrics.MetricGroup;

/**
 * Flink wrapper around {@link BatchAnchorer}. Calls are blocking, which is fine at one call per batch
 * per window. A {@link LedgerClient.LedgerUnavailableException} fails the task on purpose: Flink restarts
 * from the last checkpoint, the window fires again with the same content, and both steps are idempotent.
 */
public class AnchorBatchFunction extends RichMapFunction<MerkleBatch, BatchAnchorResult> {

    private static final long serialVersionUID = 1L;

    private final String env;
    private final ClientFactory<ObjectStore> storeFactory;
    private final ClientFactory<LedgerClient> ledgerFactory;

    private transient ObjectStore store;
    private transient LedgerClient ledger;
    private transient BatchAnchorer anchorer;
    private transient Map<LedgerClient.AnchorOutcome.Status, Counter> outcomes;
    private transient Counter objectConflicts;

    public AnchorBatchFunction(String env, ClientFactory<ObjectStore> storeFactory,
            ClientFactory<LedgerClient> ledgerFactory) {
        this.env = BatchKeys.env(env);
        this.storeFactory = storeFactory;
        this.ledgerFactory = ledgerFactory;
    }

    @Override
    public void open(OpenContext openContext) {
        store = storeFactory.create();
        ledger = ledgerFactory.create();
        anchorer = new BatchAnchorer(env, store, ledger);
        MetricGroup metrics = getRuntimeContext().getMetricGroup().addGroup("anchor");
        outcomes = new EnumMap<>(LedgerClient.AnchorOutcome.Status.class);
        for (LedgerClient.AnchorOutcome.Status s : LedgerClient.AnchorOutcome.Status.values()) {
            outcomes.put(s, metrics.counter(s.name().toLowerCase(java.util.Locale.ROOT)));
        }
        objectConflicts = metrics.counter("object_conflict");
    }

    @Override
    public BatchAnchorResult map(MerkleBatch batch) {
        BatchAnchorResult result = anchorer.anchor(batch);
        if (BatchAnchorResult.OBJECT_CONFLICT.equals(result.anchorStatus())) {
            objectConflicts.inc();
        } else {
            outcomes.get(LedgerClient.AnchorOutcome.Status.valueOf(result.anchorStatus())).inc();
        }
        return result;
    }

    @Override
    public void close() {
        if (ledger != null) {
            ledger.close();
        }
        if (store != null) {
            store.close();
        }
    }
}
