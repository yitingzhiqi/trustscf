package io.github.yitingzhiqi.trustscf.llmgateway;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only usage reports for the admin page (T621, ADR-0045). The only paths of this service that gateway-edge
 * forwards: it sets both caller headers from the verified token, and answers use the platform's error shape.
 */
@Tag(name = "Operations", description = "OPERATOR only, through gateway-edge: usage and cache reports")
@RestController
@RequestMapping("/api/llm-gateway/ops")
class OperationsController {

    private static final String OPERATOR = "OPERATOR";
    private static final int MAX_DAYS = 31;

    private final BillingSettings settings;
    private final Optional<UsageStore> store;

    OperationsController(BillingSettings settings, Optional<UsageStore> store) {
        this.settings = settings;
        this.store = store;
    }

    @Operation(summary = "Get usage and cost of all callers per day",
            description = "OPERATOR only. At most 31 days, both ends included. Amounts are strings; null when unknown.")
    @ApiResponse(responseCode = "200", description = "Usage per day, caller and model, and totals per currency")
    @ApiResponse(responseCode = "400", description = "Missing, malformed or too long date range")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @ApiResponse(responseCode = "404", description = "Billing is disabled")
    @GetMapping("/usage")
    UsageController.UsageResponse usage(
            @RequestHeader(name = "X-Caller-Id", required = false) String callerId,
            @RequestHeader(name = "X-Caller-Roles", required = false) String roles,
            @Parameter(description = "First day, UTC", example = "2026-12-01")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @Parameter(description = "Last day, UTC", example = "2026-12-07")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        requireOperator(callerId, roles);
        return UsageController.report(usageStore(from, to), from, to, null);
    }

    @Operation(summary = "Get cache results per caller and model",
            description = "OPERATOR only. At most 31 days, both ends included. Models are the requested ones, "
                    + "because a request that failed was served by none. The model calls semantic lookups make are not "
                    + "requests and appear in the usage report only.")
    @ApiResponse(responseCode = "200", description = "Requests by what the cache did with them")
    @ApiResponse(responseCode = "400", description = "Missing, malformed or too long date range")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @ApiResponse(responseCode = "404", description = "Billing is disabled")
    @GetMapping("/cache")
    CacheResponse cache(
            @RequestHeader(name = "X-Caller-Id", required = false) String callerId,
            @RequestHeader(name = "X-Caller-Roles", required = false) String roles,
            @Parameter(description = "First day, UTC", example = "2026-12-01")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @Parameter(description = "Last day, UTC", example = "2026-12-07")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        requireOperator(callerId, roles);
        return new CacheResponse(from, to, usageStore(from, to).summarizeCache(from, to));
    }

    private UsageStore usageStore(LocalDate from, LocalDate to) {
        if (to.isBefore(from) || ChronoUnit.DAYS.between(from, to) >= MAX_DAYS) {
            throw new BusinessException(CommonErrorCode.BAD_REQUEST, "Provide an inclusive range of up to 31 days");
        }
        if (!settings.enabled()) {
            throw new BusinessException(CommonErrorCode.NOT_FOUND, "Usage billing is disabled");
        }
        return store.orElseThrow();
    }

    private static void requireOperator(String callerId, String roles) {
        if (callerId == null || !ChatRoutes.CALLER_ID.matcher(callerId).matches()) {
            throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        }
        if (roles == null || Arrays.stream(roles.split(",")).map(String::trim).noneMatch(OPERATOR::equals)) {
            throw new BusinessException(CommonErrorCode.FORBIDDEN);
        }
    }

    record CacheResponse(LocalDate from, LocalDate to, List<CacheItem> items) {
    }

    /** The hit rate is {@code hits / (hits + misses)}: the other requests never had a chance to hit. */
    record CacheItem(String callerId, String endpoint, String provider, String model, long requests,
            @Schema(description = "Answered from the cache, semantic hits included") long hits,
            @Schema(description = "Hits on the same question in other words") long semanticHits,
            @Schema(description = "Looked up and not found, answers too large to keep included") long misses,
            @Schema(description = "Not cacheable, for example a non-zero temperature") long skipped,
            @Schema(description = "The caller sent Cache-Control: no-cache or no-store") long bypassed,
            @Schema(description = "Redis did not answer") long unavailable,
            @Schema(description = "The cache was switched off") long disabled,
            @Schema(description = "Tokens of the hits, which no vendor was paid for") BigInteger savedTokens) {
    }
}
