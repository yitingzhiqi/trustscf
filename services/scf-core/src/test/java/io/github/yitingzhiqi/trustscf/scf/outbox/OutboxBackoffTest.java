package io.github.yitingzhiqi.trustscf.scf.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class OutboxBackoffTest {

    private final OutboxBackoff backoff = new OutboxBackoff(Duration.ofSeconds(2), Duration.ofMinutes(5));

    @Test
    void doublesUntilTheCap() {
        assertThat(backoff.after(1)).isEqualTo(Duration.ofSeconds(2));
        assertThat(backoff.after(2)).isEqualTo(Duration.ofSeconds(4));
        assertThat(backoff.after(8)).isEqualTo(Duration.ofSeconds(256));
        assertThat(backoff.after(9)).isEqualTo(Duration.ofMinutes(5));
        assertThat(backoff.after(Integer.MAX_VALUE)).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void rejectsNonsense() {
        assertThatIllegalArgumentException().isThrownBy(() -> backoff.after(0));
        assertThatIllegalArgumentException().isThrownBy(() -> new OutboxBackoff(Duration.ZERO, Duration.ofSeconds(1)));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new OutboxBackoff(Duration.ofSeconds(2), Duration.ofSeconds(1)));
    }
}
