package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UsageSpoolTest {

    private static final ModelTarget QWEN = ModelTarget.parse("qwen/qwen-plus");

    @TempDir
    Path directory;

    static UsageRecord row(String id) {
        var date = LocalDate.of(2026, 12, 22);
        return new UsageRecord(id, date.atTime(23, 59, 59, 123_000_000), date, "knowledge", "chat", QWEN, QWEN, 200,
                "miss", 1, new UsageRecord.Tokens(1000L, 200L, 1200L), false, "CNY", new BigDecimal("0.8"),
                new BigDecimal("2"), new BigDecimal("0.00120000"), null, false, 42);
    }

    static UsageRecord unserved(String id) {
        var date = LocalDate.of(2026, 12, 22);
        return new UsageRecord(id, date.atStartOfDay(), date, "knowledge", "chat", QWEN, null, 503, "miss", 0,
                UsageRecord.Tokens.MISSING, true, null, null, null, new BigDecimal("0.00000000"), null, false, 1);
    }

    @Test
    void returnsEqualRowsInOrderAndDeletesFinishedFiles() throws IOException {
        try (var spool = new UsageSpool(directory, 100_000)) {
            assertThat(spool.peek()).isNull();
            assertThat(spool.append(row("a"))).isEqualTo(UsageSpool.Append.STORED);
            assertThat(spool.append(unserved("b"))).isEqualTo(UsageSpool.Append.STORED);
            assertThat(spool.peek().row()).isEqualTo(row("a"));
            // Not removed, so it stays first; a new row does not disturb the segment being read.
            spool.append(row("c"));
            assertThat(drain(spool)).containsExactly(row("a"), unserved("b"), row("c"));
            assertThat(spool.rows()).isZero();
        }
        assertThat(segments()).isEmpty();
    }

    @Test
    void keepsUnfinishedRowsAcrossRestarts() throws IOException {
        try (var spool = new UsageSpool(directory, 100_000)) {
            spool.append(row("a"));
            spool.append(row("b"));
            spool.peek();
            spool.remove();
        }
        try (var spool = new UsageSpool(directory, 100_000)) {
            // Progress inside a file is not stored: "a" comes back and the primary key ignores it.
            assertThat(spool.rows()).isEqualTo(2);
            spool.append(row("c"));
            assertThat(drain(spool)).containsExactly(row("a"), row("b"), row("c"));
        }
        assertThat(segments()).isEmpty();
    }

    @Test
    void reportsATornLineAndReadsTheRowsAroundIt() throws IOException {
        try (var spool = new UsageSpool(directory, 100_000)) {
            spool.append(row("a"));
            spool.append(row("b"));
        }
        Path segment = segments().getFirst();
        byte[] content = Files.readAllBytes(segment);
        try (var file = Files.newByteChannel(segment, StandardOpenOption.WRITE)) {
            file.truncate(content.length - 30);
        }
        try (var spool = new UsageSpool(directory, 100_000)) {
            spool.append(row("c"));
            assertThat(drain(spool)).containsExactly(row("a"), null, row("c"));
        }
    }

    @Test
    void refusesRowsOverTheLimitUntilSpaceIsFree() {
        try (var spool = new UsageSpool(directory, 2_000)) {
            int stored = 0;
            while (spool.append(row("r" + stored)) == UsageSpool.Append.STORED) {
                stored++;
            }
            assertThat(stored).isBetween(2, 10);
            assertThat(spool.append(row("x"))).isEqualTo(UsageSpool.Append.FULL);
            assertThat(spool.rows()).isEqualTo(stored);
            // Files this small hold one row each, so finishing one makes room for one.
            spool.peek();
            spool.remove();
            spool.peek();
            assertThat(spool.append(row("x"))).isEqualTo(UsageSpool.Append.STORED);
            assertThat(drain(spool)).hasSize(stored).endsWith(row("x"));
        }
    }

    @Test
    void countsTheRowsOfADeletedFileAsUnreadable() throws IOException {
        try (var spool = new UsageSpool(directory, 100_000)) {
            spool.append(row("a"));
            spool.append(row("b"));
        }
        try (var spool = new UsageSpool(directory, 100_000)) {
            Files.delete(segments().getFirst());
            spool.append(row("c"));
            assertThat(drain(spool)).containsExactly(null, null, row("c"));
            assertThat(spool.rows()).isZero();
        }
    }

    @Test
    void reportsFailureWhenTheDirectoryIsGoneOrTheSpoolIsClosed() throws IOException {
        var spool = new UsageSpool(directory.resolve("spool"), 100_000);
        try (spool) {
            Files.delete(directory.resolve("spool/lock"));
            Files.delete(directory.resolve("spool"));
            assertThat(spool.append(row("a"))).isEqualTo(UsageSpool.Append.FAILED);
            assertThat(spool.rows()).isZero();
        }
        assertThat(spool.append(row("a"))).isEqualTo(UsageSpool.Append.FAILED);
        assertThat(spool.peek()).isNull();
    }

    @Test
    void refusesADirectoryThatIsInUseOrNotADirectory() throws IOException {
        try (var spool = new UsageSpool(directory, 100_000)) {
            assertThat(spool.rows()).isZero();
            assertThatThrownBy(() -> new UsageSpool(directory, 100_000)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("used by another gateway");
        }
        new UsageSpool(directory, 100_000).close();
        Path file = Files.createFile(directory.resolve("file"));
        assertThatThrownBy(() -> new UsageSpool(file, 100_000)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not usable");
    }

    static List<UsageRecord> drain(UsageSpool spool) {
        var rows = new ArrayList<UsageRecord>();
        for (var entry = spool.peek(); entry != null; entry = spool.peek()) {
            rows.add(entry.row());
            spool.remove();
        }
        return rows;
    }

    private List<Path> segments() throws IOException {
        try (var files = Files.list(directory)) {
            return files.filter(file -> file.toString().endsWith(".ndjson")).sorted().toList();
        }
    }
}
