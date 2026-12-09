package io.github.yitingzhiqi.trustscf.spike.ledger.api;

import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.CANCELLED;
import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.CONFIRMED;
import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.CREATED;
import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.FINANCED;
import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.FINANCING_REQUESTED;
import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.NONE;
import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.SETTLED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class ReceivableStateTest {

    /** The table from ADR-0002. Changing it is a contract change, not a refactoring. */
    private static final Map<ReceivableState, EnumSet<ReceivableState>> EXPECTED = Map.of(
            NONE, EnumSet.of(CREATED),
            CREATED, EnumSet.of(CONFIRMED, CANCELLED),
            CONFIRMED, EnumSet.of(FINANCING_REQUESTED, SETTLED, CANCELLED),
            FINANCING_REQUESTED, EnumSet.of(FINANCED, CONFIRMED),
            FINANCED, EnumSet.of(SETTLED),
            SETTLED, EnumSet.noneOf(ReceivableState.class),
            CANCELLED, EnumSet.noneOf(ReceivableState.class));

    @Test
    void transitionTableIsPinned() {
        for (ReceivableState s : ReceivableState.values()) {
            assertThat(s.allowedNext()).as("next states of %s", s).isEqualTo(EXPECTED.get(s));
        }
        assertThat(NONE.canTransitionTo(CREATED)).isTrue();
        assertThat(CREATED.canTransitionTo(FINANCED)).isFalse();
    }

    @Test
    void codesRoundTripAndMatchTheSolidityConstants() throws IOException {
        String source = Files.readString(Path.of("../../contracts/ledger/TrustLedger.sol"));
        Matcher m = Pattern.compile("uint8 public constant STATE_([A-Z_]+) = (\\d+);").matcher(source);
        int found = 0;
        while (m.find()) {
            ReceivableState state = ReceivableState.valueOf(m.group(1));
            assertThat(state.code()).as("code of %s", state).isEqualTo(Integer.parseInt(m.group(2)));
            assertThat(ReceivableState.fromCode(state.code())).isEqualTo(state);
            found++;
        }
        assertThat(found).isEqualTo(ReceivableState.values().length);
        assertThatThrownBy(() -> ReceivableState.fromCode(99)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void solidityTransitionTableMatchesJava() throws IOException {
        String source = Files.readString(Path.of("../../contracts/ledger/TrustLedger.sol"));
        String body = source.substring(source.indexOf("function isAllowed"));
        body = body.substring(0, body.indexOf("return false;\n    }"));
        for (ReceivableState from : ReceivableState.values()) {
            Matcher branch = Pattern.compile("fromState == STATE_" + from.name() + "\\)(.*?)(?=if \\(fromState|$)",
                    Pattern.DOTALL).matcher(body);
            EnumSet<ReceivableState> solidityNext = EnumSet.noneOf(ReceivableState.class);
            if (branch.find()) {
                Matcher to = Pattern.compile("toState == STATE_([A-Z_]+)").matcher(branch.group(1));
                while (to.find()) {
                    solidityNext.add(ReceivableState.valueOf(to.group(1)));
                }
            }
            assertThat(solidityNext).as("Solidity next states of %s", from).isEqualTo(from.allowedNext());
        }
    }
}
