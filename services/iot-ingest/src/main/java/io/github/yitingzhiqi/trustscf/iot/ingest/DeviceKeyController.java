package io.github.yitingzhiqi.trustscf.iot.ingest;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.iot.api.DeviceSignatures;
import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Device provisioning: {@code PUT /api/iot/devices/{deviceId}/public-key}. PUT is idempotent by
 * itself (same key again answers 200), so it needs no Idempotency-Key header. An admin-only
 * route: gateway-edge (T108) is responsible for authenticating it.
 */
@Tag(name = "Devices", description = "Device provisioning (internal)")
@RestController
@RequestMapping("/api/iot/devices")
class DeviceKeyController {

    private static final Logger log = LoggerFactory.getLogger(DeviceKeyController.class);

    record RegisterKey(@NotBlank @Size(max = 256) String publicKey) {
    }

    private final DeviceKeyRegistry registry;

    DeviceKeyController(DeviceKeyRegistry registry) {
        this.registry = registry;
    }

    @Operation(summary = "Register the public key of a device")
    @PutMapping("/{deviceId}/public-key")
    ResponseEntity<Void> register(@PathVariable String deviceId, @Valid @RequestBody RegisterKey request) {
        if (!IotTopics.isValidId(deviceId)) {
            throw new BusinessException(IotErrorCode.INVALID_DEVICE_ID);
        }
        try {
            DeviceSignatures.decodePublicKey(request.publicKey());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(IotErrorCode.INVALID_PUBLIC_KEY);
        }
        return switch (registry.register(deviceId, request.publicKey())) {
            case CREATED -> {
                log.info("Registered public key for device {}", deviceId);
                yield ResponseEntity.status(HttpStatus.CREATED).build();
            }
            case UNCHANGED -> ResponseEntity.ok().build();
            case CONFLICT -> throw new BusinessException(IotErrorCode.DEVICE_KEY_CONFLICT);
        };
    }
}
