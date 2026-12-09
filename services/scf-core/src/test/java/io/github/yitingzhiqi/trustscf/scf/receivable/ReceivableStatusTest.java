package io.github.yitingzhiqi.trustscf.scf.receivable;

import static io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableStatus.CANCELLED;
import static io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableStatus.CONFIRMED;
import static io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableStatus.CREATED;
import static io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableStatus.FINANCED;
import static io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableStatus.FINANCING_REQUESTED;
import static io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableStatus.SETTLED;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Every one of the 6 x 6 (from, to) pairs, allowed or not. */
class ReceivableStatusTest {

    /** The only legal transitions, written out by hand so the test does not just mirror the code. */
    private static final Set<List<ReceivableStatus>> ALLOWED = Set.of(
            List.of(CREATED, CONFIRMED),
            List.of(CREATED, CANCELLED),
            List.of(CONFIRMED, FINANCING_REQUESTED),
            List.of(CONFIRMED, SETTLED),
            List.of(CONFIRMED, CANCELLED),
            List.of(FINANCING_REQUESTED, FINANCED),
            List.of(FINANCING_REQUESTED, CONFIRMED),
            List.of(FINANCED, SETTLED));

    static Stream<Arguments> allPairs() {
        List<Arguments> pairs = new ArrayList<>();
        for (ReceivableStatus from : ReceivableStatus.values()) {
            for (ReceivableStatus to : ReceivableStatus.values()) {
                pairs.add(Arguments.of(from, to, ALLOWED.contains(List.of(from, to))));
            }
        }
        return pairs.stream();
    }

    @ParameterizedTest(name = "{0} -> {1} allowed={2}")
    @MethodSource("allPairs")
    void transitionTable(ReceivableStatus from, ReceivableStatus to, boolean allowed) {
        assertThat(from.canTransitionTo(to)).isEqualTo(allowed);
    }

    @ParameterizedTest(name = "{0} -> {1} matches the ledger contract")
    @MethodSource("allPairs")
    void sameTableAsTheLedgerContract(ReceivableStatus from, ReceivableStatus to, boolean allowed) {
        // scf-core must never commit a change the chain would refuse: the outbox row could never land.
        assertThat(from.ledgerState().canTransitionTo(to.ledgerState())).isEqualTo(allowed);
    }

    @Test
    void finalStates() {
        assertThat(Stream.of(ReceivableStatus.values()).filter(ReceivableStatus::isFinal))
                .containsExactlyInAnyOrder(SETTLED, CANCELLED);
    }

    @Test
    void mapsOneToOneOntoLedgerStatesExceptNone() {
        assertThat(Stream.of(ReceivableStatus.values()).map(ReceivableStatus::ledgerState))
                .doesNotHaveDuplicates()
                .containsExactlyInAnyOrder(Stream.of(ReceivableState.values())
                        .filter(s -> s != ReceivableState.NONE).toArray(ReceivableState[]::new));
        assertThat(ReceivableState.NONE.canTransitionTo(CREATED.ledgerState())).isTrue();
    }
}
