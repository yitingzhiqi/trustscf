package io.github.yitingzhiqi.trustscf.recondatagen;

import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import java.util.List;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;

/**
 * The generator's steps, in the order the acceptance criteria require: build the originals, anchor
 * every original, and only then inject differences and submit. Anchoring first is what lets the
 * chain later tell which record was changed.
 */
final class Datagen {

    interface Ledger {
        /** Anchors the document's canonical hash; returns the ledger's message status. */
        String anchor(ReconDocument d);
    }

    interface Reconcile {
        /** Submits documents; returns how many were new. */
        int submit(String batchNo, List<ReconDocument> docs);

        JsonNode run(String batchNo);
    }

    record Result(List<ReconDocument> originals, DatasetGenerator.Injected injected, int anchored, int submittedNew,
            JsonNode run) {
    }

    private Datagen() {
    }

    /** {@code ledger} or {@code reconcile} may be null to skip that step. */
    static Result execute(DatagenConfig config, Ledger ledger, Reconcile reconcile, Consumer<String> log) {
        List<ReconDocument> originals = DatasetGenerator.originals(config.batchNo(), config.orders(), config.seed(),
                config.date());
        log.accept("Generated " + originals.size() + " original documents for batch " + config.batchNo());
        int anchored = 0;
        if (ledger != null) {
            for (ReconDocument d : originals) {
                ledger.anchor(d);
                anchored++;
            }
            log.accept("Anchored " + anchored + " originals (business key recon:<batch>:<type>:<docNo>)");
        } else {
            log.accept("Anchoring skipped: arbitration will answer UNDECIDABLE for this batch");
        }
        var injected = DatasetGenerator.inject(originals, config.inject(), config.seed());
        injected.manifest().forEach(a -> log.accept("Injected " + a.injection().cliName() + " on " + a.orderNo()
                + ": " + a.description() + " (expect " + a.expected() + ")"));
        int submittedNew = 0;
        JsonNode run = null;
        if (reconcile != null) {
            submittedNew = reconcile.submit(config.batchNo(), injected.documents());
            log.accept("Submitted " + injected.documents().size() + " documents (" + submittedNew + " new)");
            if (config.run()) {
                run = reconcile.run(config.batchNo());
            }
        }
        return new Result(originals, injected, anchored, submittedNew, run);
    }
}
