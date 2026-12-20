package io.github.yitingzhiqi.trustscf.iot.ingest.verify;

import static io.github.yitingzhiqi.trustscf.iot.ingest.verify.BatchFileTest.LINE_1;
import static io.github.yitingzhiqi.trustscf.iot.ingest.verify.BatchFileTest.LINE_2;
import static io.github.yitingzhiqi.trustscf.iot.ingest.verify.BatchFileTest.LINE_3;
import static io.github.yitingzhiqi.trustscf.iot.ingest.verify.BatchFileTest.ROOT;
import static io.github.yitingzhiqi.trustscf.iot.ingest.verify.BatchFileTest.file;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.iot.ingest.query.BatchWindowRepository;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class WindowVerifierTest {

    static final String KEY = "IOT:dev:BATCH-00000:20261209T0800Z";
    static final String OBJECT = "iot-batches/dev/BATCH-00000/20261209T0800Z.ndjson";

    static BatchWindowRepository repository(String... starts) {
        return new BatchWindowRepository(null, "trustscf") {
            @Override
            public List<Row> windows(String batchId, int limit) {
                return java.util.Arrays.stream(starts).map(s -> new Row("2026-12-09 " + s + ":00.000",
                        "2026-12-09 " + java.time.LocalTime.parse(s).plusMinutes(1) + ":00.000", "IOT:dev:" + batchId + ":x", "ab", 3, 2, 3.2, 6.11,
                        4.6, 0, "SUCCEEDED")).toList();
            }
        };
    }

    final Map<String, byte[]> objects = new HashMap<>();
    final Map<String, String> chain = new HashMap<>();
    final List<String> askedHashes = new ArrayList<>();

    final OriginalStore store = key -> Optional.ofNullable(objects.get(key));
    final LedgerVerifier ledger = (key, hash) -> {
        askedHashes.add(hash);
        String onChain = chain.get(key);
        if (onChain == null) {
            return new LedgerVerifier.Outcome(LedgerVerifier.Status.NOT_ANCHORED, null);
        }
        return new LedgerVerifier.Outcome(onChain.equals(hash) ? LedgerVerifier.Status.MATCH
                : LedgerVerifier.Status.MISMATCH, onChain);
    };
    final WindowVerifier verifier = new WindowVerifier("dev", repository("07:59", "08:00"), store, ledger);

    @Test
    void untouchedOriginalMatchesTheChain() {
        objects.put(OBJECT, file(LINE_1, LINE_2, LINE_3));
        chain.put(KEY, ROOT);
        var report = verifier.verify("BATCH-00000", "20261209T0800Z");
        assertThat(report.status()).isEqualTo(WindowVerifier.Status.MATCH);
        assertThat(report.anchorKey()).isEqualTo(KEY);
        assertThat(report.objectKey()).isEqualTo(OBJECT);
        assertThat(report.recomputedRoot()).isEqualTo(ROOT);
        assertThat(report.onChainRoot()).isEqualTo(ROOT);
        assertThat(report.readings()).isEqualTo(3);
    }

    @Test
    void editedOriginalIsAMismatch() {
        objects.put(OBJECT, file(LINE_1, LINE_3));
        chain.put(KEY, ROOT);
        var report = verifier.verify("BATCH-00000", "20261209T0800Z");
        assertThat(report.status()).isEqualTo(WindowVerifier.Status.MISMATCH);
        assertThat(report.recomputedRoot()).isNotEqualTo(ROOT);
        assertThat(report.onChainRoot()).isEqualTo(ROOT);
    }

    @Test
    void aSameRootWithForeignLinesIsStillAMismatch() {
        objects.put(OBJECT, file(LINE_1, LINE_2, LINE_3, "{}"));
        chain.put(KEY, ROOT);
        var report = verifier.verify("BATCH-00000", "20261209T0800Z");
        assertThat(report.status()).isEqualTo(WindowVerifier.Status.MISMATCH);
        assertThat(report.problems()).containsExactly("line 4: not a valid signed reading");
    }

    @Test
    void missingObjectAndMissingAnchorAreReported() {
        assertThat(verifier.verify("BATCH-00000", "20261209T0800Z").status())
                .isEqualTo(WindowVerifier.Status.OBJECT_MISSING);
        objects.put(OBJECT, file(LINE_1, LINE_2, LINE_3));
        assertThat(verifier.verify("BATCH-00000", "20261209T0800Z").status())
                .isEqualTo(WindowVerifier.Status.NOT_ANCHORED);
    }

    @Test
    void anUnreadableFileNeverMatches() {
        objects.put(OBJECT, file("garbage"));
        chain.put(KEY, ROOT);
        var report = verifier.verify("BATCH-00000", "20261209T0800Z");
        assertThat(report.status()).isEqualTo(WindowVerifier.Status.MISMATCH);
        assertThat(askedHashes).containsExactly(WindowVerifier.NO_ROOT);
    }

    @Test
    void unknownOrMalformedWindowsAreRejected() {
        assertThatThrownBy(() -> verifier.verify("BATCH-00000", "20261209T0900Z"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(VerifyErrorCode.WINDOW_NOT_FOUND));
        for (String bad : List.of("2026-12-09T08:00Z", "20261309T0800Z", "20261209T080Z", "../x")) {
            assertThatThrownBy(() -> verifier.verify("BATCH-00000", bad)).as(bad)
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.errorCode()).isEqualTo(VerifyErrorCode.INVALID_WINDOW));
        }
    }
}
