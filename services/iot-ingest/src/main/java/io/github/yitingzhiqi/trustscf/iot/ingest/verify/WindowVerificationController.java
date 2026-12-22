package io.github.yitingzhiqi.trustscf.iot.ingest.verify;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import software.amazon.awssdk.core.exception.SdkException;

/**
 * {@code GET /api/iot/batches/{batchId}/windows/{window}/verification}: recompute a window's Merkle root from its
 * original file and compare it with the chain (T602). Read-only; gateway-edge forwards GET under
 * {@code /api/iot/batches/**} only. Every answer about the data is 200 with a status; 4xx and 503 mean the
 * question could not be asked.
 */
@Tag(name = "Batches", description = "Temperature windows of a shipment batch")
@RestController
@RequestMapping("/api/iot/batches")
class WindowVerificationController {

    private final WindowVerifier verifier;

    WindowVerificationController(WindowVerifier verifier) {
        this.verifier = verifier;
    }

    @Operation(summary = "Verify a window against the chain",
            description = "Recomputes the Merkle root from the original readings. A mismatch is a normal answer "
                    + "(200).")
    @ApiResponse(responseCode = "200", description = "The comparison")
    @ApiResponse(responseCode = "400", description = "Malformed batch id or window")
    @ApiResponse(responseCode = "404", description = "No such window")
    @ApiResponse(responseCode = "503",
            description = "Object storage, the ledger or the time-series store cannot be reached")
    @GetMapping("/{batchId}/windows/{window}/verification")
    WindowVerifier.Report verify(@PathVariable String batchId, @PathVariable String window) {
        if (!IotTopics.isValidId(batchId)) {
            throw new BusinessException(VerifyErrorCode.INVALID_BATCH_ID);
        }
        try {
            return verifier.verify(batchId, window);
        } catch (RestClientException | SdkException | IllegalStateException e) {
            throw new BusinessException(VerifyErrorCode.VERIFY_UNAVAILABLE,
                    VerifyErrorCode.VERIFY_UNAVAILABLE.defaultMessage(), e);
        }
    }
}
