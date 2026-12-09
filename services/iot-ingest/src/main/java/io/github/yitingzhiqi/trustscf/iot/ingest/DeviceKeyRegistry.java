package io.github.yitingzhiqi.trustscf.iot.ingest;

import java.security.PublicKey;

/** Device id to Ed25519 public key. iot-ingest owns this data (ADR-005: device state in Redis). */
public interface DeviceKeyRegistry {

    /** Result of {@link #register}. */
    enum Registration {
        CREATED,
        /** Same key was already registered: registering is idempotent. */
        UNCHANGED,
        /** Another key is registered; keys are never silently replaced (that would allow hijacking). */
        CONFLICT
    }

    Registration register(String deviceId, String publicKeyBase64);

    /** The device's public key, or {@code null} when the device is unknown. */
    PublicKey find(String deviceId);
}
