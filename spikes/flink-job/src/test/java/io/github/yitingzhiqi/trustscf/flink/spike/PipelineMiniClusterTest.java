package io.github.yitingzhiqi.trustscf.flink.spike;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.junit.jupiter.api.Test;

/**
 * Runs the real pipeline on Flink's in-process MiniCluster (no Kafka, no ClickHouse): proves the
 * job graph builds, serializes and executes on the JDK running the build, which must be 21.
 */
class PipelineMiniClusterTest {

    @Test
    void runsOnJdk21() {
        assertThat(Runtime.version().feature()).isEqualTo(21);
    }

    @Test
    void dropsInvalidRecordsAndFormatsTheRest() throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.createLocalEnvironment(2);
        List<String> input = List.of(
                TelemetryParserTest.json("E-1", "DEV-1", 1765134000000L, 4.0, 80),
                "garbage",
                TelemetryParserTest.json("E-2", "DEV-1", 1765134001000L, 99.0, 80),
                TelemetryParserTest.json("E-3", "DEV-2", 1765134002000L, 5.5, 81));

        List<String> rows = IotTelemetryJob.pipeline(env.fromData(input)).executeAndCollect(10);

        assertThat(rows).hasSize(2);
        assertThat(rows).anySatisfy(r -> assertThat(r).contains("\"event_id\":\"E-1\""));
        assertThat(rows).anySatisfy(r -> assertThat(r).contains("\"event_id\":\"E-3\""));
    }
}
