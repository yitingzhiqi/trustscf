package io.github.yitingzhiqi.trustscf.spike.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ValueTypesTest {

    @ParameterizedTest
    @ValueSource(strings = {"RCV-2026-000123", "DOC:contract-42:v2", "batch.20261207_01"})
    void acceptsOpaqueBusinessKeys(String value) {
        assertThat(BusinessKey.of(value).value()).isEqualTo(value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "-leading-dash", "张三的应收", "a b", "user@example.com", "a/b"})
    void rejectsKeysThatCouldCarryPersonalDataOrBreakParsing(String value) {
        assertThatThrownBy(() -> BusinessKey.of(value)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsOverlongKeys() {
        assertThat(BusinessKey.of("K".repeat(BusinessKey.MAX_LENGTH))).isNotNull();
        assertThatThrownBy(() -> BusinessKey.of("K".repeat(BusinessKey.MAX_LENGTH + 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BusinessKey.of(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void digestIsExactly32NonZeroBytesAndImmutable() {
        byte[] raw = new byte[32];
        raw[0] = 1;
        Digest d = Digest.of(raw);
        raw[0] = 2;
        assertThat(d.toBytes()[0]).isEqualTo((byte) 1);
        d.toBytes()[0] = 3;
        assertThat(d.toBytes()[0]).isEqualTo((byte) 1);

        assertThatThrownBy(() -> Digest.of(new byte[31])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Digest.of(new byte[32])).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void digestHexRoundTripAndKnownSha256() {
        Digest abc = Digest.sha256("abc".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(abc.toHex()).isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(Digest.ofHex("0x" + abc.toHex())).isEqualTo(abc).hasSameHashCodeAs(abc);
    }

    @Test
    void verifyResultIsConsistent() {
        Digest a = Digest.sha256(new byte[] {1});
        Digest b = Digest.sha256(new byte[] {2});
        assertThat(VerifyResult.compare(a, Optional.of(a)).matches()).isTrue();
        assertThat(VerifyResult.compare(a, Optional.of(b)).status()).isEqualTo(VerifyResult.Status.MISMATCH);
        assertThat(VerifyResult.compare(a, Optional.empty()).status()).isEqualTo(VerifyResult.Status.NOT_ANCHORED);
        assertThatThrownBy(() -> new VerifyResult(VerifyResult.Status.MATCH, Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stateChangeAndEventsValidateTheirShape() {
        BusinessKey k = BusinessKey.of("K1");
        assertThatThrownBy(() -> new StateChangeRequest(k, RequestId.of("REQ-1"), ReceivableState.CREATED, ReceivableState.NONE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LedgerEvent(LedgerEvent.Kind.ANCHOR, k, null, null, null, 1, Instant.EPOCH))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LedgerEvent(LedgerEvent.Kind.STATE_CHANGE, k, null,
                        ReceivableState.NONE, null, 1, Instant.EPOCH))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new LedgerUnavailableException("down", null).isRetryable()).isTrue();
        assertThat(new HashConflictException(k).isRetryable()).isFalse();
    }

    @Test
    void requestIdsAreOpaqueGeneratedIds() {
        assertThat(RequestId.of("MSG-2026-0001:retry.1").value()).isEqualTo("MSG-2026-0001:retry.1");
        assertThat(RequestId.random().value()).hasSize(36);
        assertThatThrownBy(() -> RequestId.of("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RequestId.of("张三 的请求")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RequestId.of("x".repeat(RequestId.MAX_LENGTH + 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StateChangeRequest(BusinessKey.of("K1"), null, ReceivableState.NONE,
                ReceivableState.CREATED)).isInstanceOf(NullPointerException.class);
    }
}
