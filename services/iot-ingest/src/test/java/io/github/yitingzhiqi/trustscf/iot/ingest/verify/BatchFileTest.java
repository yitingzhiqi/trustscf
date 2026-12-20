package io.github.yitingzhiqi.trustscf.iot.ingest.verify;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class BatchFileTest {

    static final String BATCH = "BATCH-00000";
    static final long START = Instant.parse("2026-12-09T08:00:00Z").toEpochMilli();
    static final long END = START + 60_000;

    /** Three readings in file order; leaf order is DEV-000000:9, DEV-000000:10, DEV-000001:2 (seq as a number). */
    static final String LINE_1 = "{\"eventId\":\"DEV-000001:2\",\"rawPayload\":\"eyJkZXZpY2VJZCI6IkRFVi0wMDAwMDEiLCJiYXRjaElkIjoiQkFUQ0gtMDAwMDAiLCJzZXEiOjIsInRzIjoiMjAyNi0xMi0wOVQwODowMDoyMFoiLCJ0ZW1wZXJhdHVyZSI6NC41LCJodW1pZGl0eSI6ODAuMH0=\",\"signature\":\"c2lnLTE=\"}";
    static final String LINE_2 = "{\"eventId\":\"DEV-000000:10\",\"rawPayload\":\"eyJkZXZpY2VJZCI6IkRFVi0wMDAwMDAiLCJiYXRjaElkIjoiQkFUQ0gtMDAwMDAiLCJzZXEiOjEwLCJ0cyI6IjIwMjYtMTItMDlUMDg6MDA6MzBaIiwidGVtcGVyYXR1cmUiOjYuMTEsImh1bWlkaXR5Ijo4MS41fQ==\",\"signature\":\"c2lnLTI=\"}";
    static final String LINE_3 = "{\"eventId\":\"DEV-000000:9\",\"rawPayload\":\"eyJkZXZpY2VJZCI6IkRFVi0wMDAwMDAiLCJiYXRjaElkIjoiQkFUQ0gtMDAwMDAiLCJzZXEiOjksInRzIjoiMjAyNi0xMi0wOVQwODowMDoxMFoiLCJ0ZW1wZXJhdHVyZSI6My4yLCJodW1pZGl0eSI6NzksInRyYW5zcG9ydEVuZCI6dHJ1ZX0=\",\"signature\":\"c2lnLTM=\"}";
    /**
     * Computed independently (Python hashlib, struct) from the format in docs/iot/merkle-batches.md: leaf =
     * SHA-256(0x00 || uint32_be(len) || payload || signature), RFC 6962 nodes. Changing it breaks every anchored root.
     */
    static final String ROOT = "b8440918dd39349873ee459180f6e416d12d91bafafdf5fb71c2c5076efed568";

    static byte[] file(String... lines) {
        return (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void recomputesThePinnedRootWhateverTheLineOrder() {
        var result = BatchFile.verify(file(LINE_1, LINE_2, LINE_3), BATCH, START, END);
        assertThat(result.recomputedRoot()).isEqualTo(ROOT);
        assertThat(result.readings()).isEqualTo(3);
        assertThat(result.problems()).isEmpty();

        assertThat(BatchFile.verify(file(LINE_3, LINE_1, LINE_2), BATCH, START, END).recomputedRoot()).isEqualTo(ROOT);
    }

    @Test
    void anEditedReadingChangesTheRootEvenWithTheSignatureLeftAsIs() {
        // The P1 demo's tampering: 6.11 -> 3.99 inside the signed payload, signature untouched.
        String payload = new String(Base64.getDecoder().decode(
                "eyJkZXZpY2VJZCI6IkRFVi0wMDAwMDAiLCJiYXRjaElkIjoiQkFUQ0gtMDAwMDAiLCJzZXEiOjEwLCJ0cyI6IjIwMjYtMTItMDlUMDg6MDA6MzBaIiwidGVtcGVyYXR1cmUiOjYuMTEsImh1bWlkaXR5Ijo4MS41fQ=="),
                StandardCharsets.UTF_8).replace("6.11", "3.99");
        String edited = "{\"eventId\":\"DEV-000000:10\",\"rawPayload\":\""
                + Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8))
                + "\",\"signature\":\"c2lnLTI=\"}";
        var result = BatchFile.verify(file(LINE_1, edited, LINE_3), BATCH, START, END);
        assertThat(result.recomputedRoot()).isNotEqualTo(ROOT);
        assertThat(result.problems()).isEmpty();
    }

    @Test
    void aRemovedReadingChangesTheRoot() {
        assertThat(BatchFile.verify(file(LINE_1, LINE_3), BATCH, START, END).recomputedRoot()).isNotEqualTo(ROOT);
    }

    @Test
    void linesTheJobNeverWritesAreProblems() {
        var result = BatchFile.verify(file(LINE_1, "not json", LINE_2, LINE_3, LINE_3), BATCH, START, END);
        assertThat(result.problems()).containsExactly("line 2: not a valid signed reading",
                "duplicate event ids: the job writes each reading once");
        // Duplicates are deduped as the job does, so the root itself is unchanged; the problem makes it MISMATCH.
        assertThat(result.recomputedRoot()).isEqualTo(ROOT);
    }

    @Test
    void readingsFromAnotherWindowOrBatchAreProblems() {
        var shifted = BatchFile.verify(file(LINE_1, LINE_2, LINE_3), BATCH, START + 15_000, END);
        assertThat(shifted.problems()).containsExactly("line 3: DEV-000000:9 is outside the window");
        var otherBatch = BatchFile.verify(file(LINE_1), "BATCH-00001", START, END);
        assertThat(otherBatch.problems()).containsExactly("line 1: DEV-000001:2 belongs to batch BATCH-00000");
    }

    @Test
    void anEventIdThatDoesNotNameTheSignedReadingIsInvalid() {
        assertThat(BatchFile.parseLine(LINE_1.replace("DEV-000001:2", "DEV-000001:3"))).isEmpty();
        assertThat(BatchFile.parseLine(LINE_1.replace("c2lnLTE=", ""))).isEmpty();
    }

    @Test
    void anEmptyFileHasNoRoot() {
        var result = BatchFile.verify(new byte[0], BATCH, START, END);
        assertThat(result.recomputedRoot()).isNull();
        assertThat(result.readings()).isZero();
    }
}
