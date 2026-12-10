package io.github.yitingzhiqi.trustscf.p2demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class P2ConfigTest {

    @Test
    void defaultsToTheStoryPhaseOnTheDemoPorts() {
        P2Config c = P2Config.parse(new String[] {"--manifest", "m.json"});

        assertThat(c.phase()).isEqualTo(P2Config.Phase.STORY);
        assertThat(c.knowledgeUrl()).hasToString("http://127.0.0.1:28083");
        assertThat(c.ledgerUrl()).hasToString("http://127.0.0.1:28080");
        assertThat(c.waitFor()).isEqualTo(Duration.ofSeconds(300));
        assertThat(c.tamperedValue()).isNull();
    }

    @Test
    void tamperedPhaseNeedsTheEditedFigure() {
        assertThatThrownBy(() -> P2Config.parse(new String[] {"--manifest", "m", "--phase", "tampered"}))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("--tampered-value");
        assertThatThrownBy(() -> P2Config.parse(
                new String[] {"--manifest", "m", "--phase", "tampered", "--tampered-value", "6x"}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(P2Config.parse(new String[] {"--manifest", "m", "--phase", "tampered", "--tampered-value", "68211"})
                .tamperedValue()).isEqualTo("68211");
    }

    @Test
    void rejectsBadInput() {
        assertThatThrownBy(() -> P2Config.parse(new String[] {})).hasMessageContaining("--manifest");
        assertThatThrownBy(() -> P2Config.parse(new String[] {"--manifest"})).hasMessageContaining("missing value");
        assertThatThrownBy(() -> P2Config.parse(new String[] {"--manifest", "m", "--phase", "x"}))
                .hasMessageContaining("story or tampered");
        assertThatThrownBy(() -> P2Config.parse(new String[] {"--manifest", "m", "--knowledge-url", "ftp://x"}))
                .hasMessageContaining("http");
        assertThatThrownBy(() -> P2Config.parse(new String[] {"--manifest", "m", "--wait", "PT0S"}))
                .hasMessageContaining("positive");
        assertThatThrownBy(() -> P2Config.parse(new String[] {"--help"})).hasMessage("help");
    }
}
