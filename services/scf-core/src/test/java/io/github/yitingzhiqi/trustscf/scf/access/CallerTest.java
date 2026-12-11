package io.github.yitingzhiqi.trustscf.scf.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import org.junit.jupiter.api.Test;

class CallerTest {

    @Test
    void parsesTheGatewayHeaders() {
        var caller = Caller.of("B1", "BUYER,RISK_AGENT,SOMETHING_ELSE");
        assertThat(caller.id()).isEqualTo("B1");
        assertThat(caller.roles()).containsExactlyInAnyOrder(Role.BUYER, Role.RISK_AGENT);
        assertThat(caller.is(Role.BUYER, "B1")).isTrue();
        assertThat(caller.is(Role.BUYER, "B2")).isFalse();
        assertThat(caller.is(Role.SUPPLIER, "B1")).isFalse();
    }

    @Test
    void everyPartyIdIsAValidCallerId() {
        assertThat(Caller.of("BUYER:001", "BUYER").is(Role.BUYER, "BUYER:001")).isTrue();
        assertThat(Caller.of("x".repeat(64), "SUPPLIER").id()).hasSize(64);
    }

    @Test
    void noRolesHeaderMeansNoRoles() {
        assertThat(Caller.of("B1", null).roles()).isEmpty();
        assertThat(Caller.of("B1", "").roles()).isEmpty();
    }

    @Test
    void roleNamesAreExact() {
        assertThat(Caller.of("F1", "funder, FUNDERS,FUNDER_X").roles()).isEmpty();
    }

    @Test
    void aMissingOrMalformedCallerIdIsUnauthorized() {
        for (String bad : new String[] {null, "", " ", "a b", "a\nb", "a/b", "x".repeat(65)}) {
            assertThatThrownBy(() -> Caller.of(bad, "FUNDER")).as(String.valueOf(bad))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).errorCode().code())
                    .isEqualTo("COMMON.UNAUTHORIZED");
        }
    }
}
