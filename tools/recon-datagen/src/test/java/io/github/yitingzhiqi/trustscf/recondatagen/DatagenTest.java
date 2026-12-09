package io.github.yitingzhiqi.trustscf.recondatagen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class DatagenTest {

    private final List<String> calls = new ArrayList<>();
    private final List<ReconDocument> anchored = new ArrayList<>();
    private final List<ReconDocument> submitted = new ArrayList<>();

    private final Datagen.Ledger ledger = d -> {
        calls.add("anchor");
        anchored.add(d);
        return "SUCCEEDED";
    };

    private final Set<String> stored = new HashSet<>();

    private final Datagen.Reconcile reconcile = new Datagen.Reconcile() {
        @Override
        public Set<String> existing(String batchNo) {
            return Set.copyOf(stored);
        }

        @Override
        public int submit(String batchNo, List<ReconDocument> docs) {
            calls.add("submit");
            submitted.addAll(docs);
            docs.forEach(d -> stored.add(Datagen.versionKey(d)));
            return docs.size();
        }

        @Override
        public JsonNode run(String batchNo) {
            calls.add("run");
            return null;
        }
    };

    @Test
    void anchorsEveryOriginalBeforeAnythingIsSubmitted() {
        var config = DatagenConfig.parse(new String[] {"--orders", "12", "--run"});
        var result = Datagen.execute(config, ledger, reconcile, line -> { });

        assertThat(anchored).isEqualTo(result.originals());
        assertThat(submitted).isEqualTo(result.injected().documents());
        assertThat(calls.indexOf("submit")).isEqualTo(result.originals().size());
        assertThat(calls.getLast()).isEqualTo("run");
        assertThat(result.injected().manifest()).hasSize(Injection.values().length);
    }

    @Test
    void aCleanBatchNeedsNoInjection() {
        var config = DatagenConfig.parse(new String[] {"--inject", "none", "--orders", "2"});
        var result = Datagen.execute(config, ledger, reconcile, line -> { });
        assertThat(result.injected().manifest()).isEmpty();
        assertThat(submitted).isEqualTo(result.originals());
    }

    @Test
    void rerunningTheSameDatasetIsAllowedButAnotherOneIsRefused() {
        Datagen.execute(DatagenConfig.parse(new String[] {"--orders", "3", "--inject", "duplicate-payment"}), ledger,
                reconcile, line -> { });
        Datagen.execute(DatagenConfig.parse(new String[] {"--orders", "3", "--inject", "duplicate-payment"}), ledger,
                reconcile, line -> { });
        assertThatThrownBy(() -> Datagen.execute(
                DatagenConfig.parse(new String[] {"--orders", "3", "--inject", "missing-payment"}), ledger, reconcile,
                line -> { })).hasMessageContaining("already holds a different dataset");
    }

    @Test
    void stepsCanBeSkipped() {
        var config = DatagenConfig.parse(new String[] {"--ledger-url", "none", "--reconcile-url", "none"});
        var result = Datagen.execute(config, null, null, line -> { });
        assertThat(result.anchored()).isZero();
        assertThat(result.injected().documents()).isNotEmpty();
    }

    @Test
    void parsesInjectionSpecs() {
        var config = DatagenConfig.parse(new String[] {"--orders", "5", "--inject",
                "missing-receipt=2,invoice-amount", "--batch", "BATCH-00001"});
        assertThat(config.inject()).containsEntry(Injection.MISSING_RECEIPT, 2)
                .containsEntry(Injection.INVOICE_AMOUNT, 1).hasSize(2);
        assertThat(DatagenConfig.parse(new String[] {"--inject", "none"}).inject()).isEmpty();
    }

    @Test
    void rejectsBadOptions() {
        assertThatThrownBy(() -> DatagenConfig.parse(new String[] {"--batch", "a:b"})).hasMessageContaining("--batch");
        assertThatThrownBy(() -> DatagenConfig.parse(new String[] {"--orders", "3"}))
                .hasMessageContaining("--inject needs 10 orders");
        assertThatThrownBy(() -> DatagenConfig.parse(new String[] {"--inject", "nope"}))
                .hasMessageContaining("Unknown injection");
        assertThatThrownBy(() -> DatagenConfig.parse(new String[] {"--orders"})).hasMessageContaining("needs a value");
    }
}
