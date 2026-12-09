package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class VerifyBatchToolTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private int run(String... args) {
        return VerifyBatchTool.run(args, Map.of(), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @Test
    void usageErrorsExitWith64BeforeTouchingAnyService() {
        assertThat(run()).isEqualTo(64);
        assertThat(run("--batch", "BATCH-1")).isEqualTo(64);
        assertThat(run("--batch", "../etc", "--window", "20261209T0800Z")).isEqualTo(64);
        assertThat(run("--batch", "BATCH-1", "--window", "soon")).isEqualTo(64);
        assertThat(run("--batch", "BATCH-1", "--window", "20261209T0800Z", "--window-size", "ten")).isEqualTo(64);
        assertThat(run("--batch")).isEqualTo(64);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("Usage:");
    }

    @Test
    void exitCodesFollowTheStatus() {
        for (var s : BatchVerifier.Status.values()) {
            int code = VerifyBatchTool.print(new BatchVerifier.Report(s, "k", "o", null, null, 0, List.of("p")),
                    new PrintStream(out, true, StandardCharsets.UTF_8));
            assertThat(code).isEqualTo(s.ordinal() == 0 ? 0 : s.ordinal());
        }
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("status:          MISMATCH", "problem:         p");
    }
}
