package io.github.yitingzhiqi.trustscf.iot.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class DeviceSignaturesTest {

    private static final byte[] PAYLOAD = "{\"deviceId\":\"DEV-000001\",\"seq\":1}".getBytes(StandardCharsets.UTF_8);

    @Test
    void signatureVerifiesWithTheMatchingPublicKey() {
        var keys = DeviceSignatures.generateKeyPair();

        var sig = DeviceSignatures.sign(keys.getPrivate(), PAYLOAD);

        assertThat(DeviceSignatures.verify(keys.getPublic(), PAYLOAD, sig)).isTrue();
    }

    @Test
    void anyChangedByteFailsVerification() {
        var keys = DeviceSignatures.generateKeyPair();
        var sig = DeviceSignatures.sign(keys.getPrivate(), PAYLOAD);
        var tampered = PAYLOAD.clone();
        tampered[tampered.length - 2] = '2';

        assertThat(DeviceSignatures.verify(keys.getPublic(), tampered, sig)).isFalse();
    }

    @Test
    void anotherDevicesKeyFailsVerification() {
        var device = DeviceSignatures.generateKeyPair();
        var attacker = DeviceSignatures.generateKeyPair();

        var forged = DeviceSignatures.sign(attacker.getPrivate(), PAYLOAD);

        assertThat(DeviceSignatures.verify(device.getPublic(), PAYLOAD, forged)).isFalse();
    }

    @Test
    void malformedSignaturesAreRejectedWithoutThrowing() {
        var keys = DeviceSignatures.generateKeyPair();

        assertThat(DeviceSignatures.verify(keys.getPublic(), PAYLOAD, "not base64!")).isFalse();
        assertThat(DeviceSignatures.verify(keys.getPublic(), PAYLOAD, "")).isFalse();
        assertThat(DeviceSignatures.verify(keys.getPublic(), PAYLOAD,
                Base64.getEncoder().encodeToString(new byte[64]))).isFalse();
        assertThat(DeviceSignatures.verify(keys.getPublic(), PAYLOAD, null)).isFalse();
        assertThat(DeviceSignatures.verify(null, PAYLOAD, "AAAA")).isFalse();
    }

    @Test
    void keysRoundTripThroughTheirBase64Encodings() {
        var keys = DeviceSignatures.generateKeyPair();

        var publicKey = DeviceSignatures.decodePublicKey(DeviceSignatures.encodePublicKey(keys.getPublic()));
        var privateKey = DeviceSignatures.decodePrivateKey(DeviceSignatures.encodePrivateKey(keys.getPrivate()));

        assertThat(DeviceSignatures.verify(publicKey, PAYLOAD, DeviceSignatures.sign(privateKey, PAYLOAD))).isTrue();
    }

    @Test
    void invalidKeyEncodingsAreRejected() {
        assertThatThrownBy(() -> DeviceSignatures.decodePublicKey("%%%")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DeviceSignatures.decodePublicKey(Base64.getEncoder().encodeToString(new byte[12])))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DeviceSignatures.decodePublicKey(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DeviceSignatures.decodePrivateKey("AAAA")).isInstanceOf(IllegalArgumentException.class);
    }
}
