package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class BatchKeysTest {

    private static final long START = Instant.parse("2026-12-09T08:10:00Z").toEpochMilli();
    /** The ledger's business key rule (ledger-api BusinessKey). */
    private static final Pattern LEDGER_KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9:._-]*");

    @Test
    void keysFollowFromBatchAndWindow() {
        assertThat(BatchKeys.businessKey("dev", "BATCH-00000", START)).isEqualTo("IOT:dev:BATCH-00000:20261209T0810Z");
        assertThat(BatchKeys.objectKey("dev", "BATCH-00000", START))
                .isEqualTo("iot-batches/dev/BATCH-00000/20261209T0810Z.ndjson");
    }

    @Test
    void longestKeyFitsTheLedgerRules() {
        String key = BatchKeys.businessKey("e".repeat(32), "b".repeat(64), START);
        assertThat(key.length()).isLessThanOrEqualTo(128);
        assertThat(LEDGER_KEY.matcher(key).matches()).isTrue();
    }

    @Test
    void parsesLabelsAndInstants() {
        assertThat(BatchKeys.parseWindowStart("20261209T0810Z")).isEqualTo(START);
        assertThat(BatchKeys.parseWindowStart("2026-12-09T08:10:00Z")).isEqualTo(START);
        assertThatThrownBy(() -> BatchKeys.parseWindowStart("2026-12-09T08:10:30Z"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BatchKeys.parseWindowStart("tomorrow")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNamesOutsideTheAlphabet() {
        assertThatThrownBy(() -> BatchKeys.businessKey("dev/1", "B", START)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BatchKeys.businessKey("e".repeat(33), "B", START))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BatchKeys.objectKey("dev", "../B", START)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BatchKeys.objectKey("dev", "B", START + 1)).isInstanceOf(IllegalArgumentException.class);
    }
}
