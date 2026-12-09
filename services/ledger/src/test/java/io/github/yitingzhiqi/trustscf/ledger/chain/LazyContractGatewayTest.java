package io.github.yitingzhiqi.trustscf.ledger.chain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LazyContractGatewayTest {

    @Test
    void connectsOnFirstUseAndRetriesAfterAFailedConnect() {
        var connects = new AtomicInteger();
        ContractGateway real = mock(ContractGateway.class);
        when(real.call("getState", List.of("K"))).thenReturn(List.of(1));
        var gateway = new LazyContractGateway(() -> {
            if (connects.incrementAndGet() == 1) {
                throw new IllegalStateException("node unreachable");
            }
            return real;
        }, () -> {
        });

        assertThat(connects).as("nothing happens at construction").hasValue(0);
        assertThatThrownBy(() -> gateway.call("getState", List.of("K")))
                .isInstanceOf(LedgerUnavailableException.class)
                .hasRootCauseMessage("node unreachable");
        assertThat(gateway.call("getState", List.of("K"))).containsExactly(1);
        assertThat(gateway.call("getState", List.of("K"))).containsExactly(1);
        assertThat(connects).as("connected once after the failure, then reused").hasValue(2);
    }

    @Test
    void closeRunsTheShutdownHook() {
        var closed = new AtomicBoolean();
        new LazyContractGateway(() -> mock(ContractGateway.class), () -> closed.set(true)).close();
        assertThat(closed).isTrue();
    }
}
