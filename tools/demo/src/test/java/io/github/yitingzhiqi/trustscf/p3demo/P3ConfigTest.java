package io.github.yitingzhiqi.trustscf.p3demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class P3ConfigTest {

    @Test
    void defaultsToTheStoryPhaseOnTheDemoPorts() {
        P3Config c = P3Config.parse(new String[] {"--state", "s.json"});

        assertThat(c.phase()).isEqualTo(P3Config.Phase.STORY);
        assertThat(c.scfUrl()).hasToString("http://127.0.0.1:38081");
        assertThat(c.agentUrl()).hasToString("http://127.0.0.1:38085");
        assertThat(c.batchOk()).isEqualTo("BATCH-00000");
        assertThat(c.batchHot()).isEqualTo("BATCH-00001");
        assertThat(c.runId()).startsWith("P3-");
        assertThat(c.waitFor()).isEqualTo(Duration.ofSeconds(300));
    }

    @Test
    void acceptsEveryOption() {
        P3Config c = P3Config.parse(new String[] {"--state", "s", "--phase", "tampered", "--run-id", "R-1",
                "--batch-ok", "B1", "--batch-hot", "B2", "--wait", "PT5S", "--knowledge-url", "http://k:1"});

        assertThat(c.phase()).isEqualTo(P3Config.Phase.TAMPERED);
        assertThat(c.runId()).isEqualTo("R-1");
        assertThat(c.knowledgeUrl()).hasToString("http://k:1");
    }

    @Test
    void acceptsThePlantPhaseOfTheWebDemo() {
        assertThat(P3Config.parse(new String[] {"--state", "s", "--phase", "plant"}).phase())
                .isEqualTo(P3Config.Phase.PLANT);
    }

    @Test
    void rejectsBadInput() {
        assertThatThrownBy(() -> P3Config.parse(new String[] {})).hasMessageContaining("--state");
        assertThatThrownBy(() -> P3Config.parse(new String[] {"--state"})).hasMessageContaining("missing value");
        assertThatThrownBy(() -> P3Config.parse(new String[] {"--state", "s", "--phase", "x"}))
                .hasMessageContaining("story, tampered or plant");
        assertThatThrownBy(() -> P3Config.parse(new String[] {"--state", "s", "--agent-url", "ftp://x"}))
                .hasMessageContaining("http");
        assertThatThrownBy(() -> P3Config.parse(new String[] {"--state", "s", "--wait", "PT0S"}))
                .hasMessageContaining("positive");
        assertThatThrownBy(() -> P3Config.parse(new String[] {"--state", "s", "--batch-ok", "B 1"}))
                .hasMessageContaining("--batch-ok");
        assertThatThrownBy(() -> P3Config.parse(new String[] {"--state", "s", "--batch-ok", "B", "--batch-hot", "B"}))
                .hasMessageContaining("differ");
        assertThatThrownBy(() -> P3Config.parse(new String[] {"--state", "s", "--run-id", "a;b"}))
                .hasMessageContaining("--run-id");
        assertThatThrownBy(() -> P3Config.parse(new String[] {"--help"})).hasMessage("help");
    }
}
