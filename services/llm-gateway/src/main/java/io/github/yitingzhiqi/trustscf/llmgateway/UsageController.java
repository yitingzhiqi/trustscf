package io.github.yitingzhiqi.trustscf.llmgateway;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Usage", description = "Tokens and cost")
@RestController
final class UsageController {

    private final BillingSettings settings;
    private final Optional<UsageStore> store;

    UsageController(BillingSettings settings, Optional<UsageStore> store) {
        this.settings = settings;
        this.store = store;
    }

    @Operation(summary = "Get usage and cost per day",
            description = "Callers see their own usage; administrators see everyone's. At most 31 days, both ends "
                    + "included.")
    @ApiResponse(responseCode = "200", description = "Usage per day, caller and model")
    @ApiResponse(responseCode = "400", description = "Missing, malformed or too long date range")
    @ApiResponse(responseCode = "401", description = "`X-Caller-Id` is missing or malformed")
    @ApiResponse(responseCode = "403", description = "Another caller's usage was requested")
    @ApiResponse(responseCode = "404", description = "Billing is disabled")
    @GetMapping("/v1/usage")
    UsageResponse usage(HttpServletRequest request,
            @Parameter(required = true, description = "First day, UTC", example = "2026-12-01")
            @RequestParam(name = "from", required = false) String start,
            @Parameter(required = true, description = "Last day, UTC", example = "2026-12-07")
            @RequestParam(name = "to", required = false) String end,
            @Parameter(description = "Only this caller; administrators may name any")
            @RequestParam(name = "callerId", required = false) String filter) {
        if (!settings.enabled()) {
            throw new GatewayError(404, "invalid_request_error", "billing_disabled", "Usage billing is disabled");
        }
        String caller = callerId(request);
        boolean admin = settings.adminCallers().contains(caller);
        if (!admin && filter != null && !caller.equals(filter)) {
            throw new GatewayError(403, "permission_error", "forbidden", "Cannot query another caller's usage");
        }
        if (filter != null && !ChatRoutes.CALLER_ID.matcher(filter).matches()) {
            throw GatewayError.invalid("invalid_caller_id", "Invalid callerId filter");
        }
        LocalDate from = parseDate(start);
        LocalDate to = parseDate(end);
        if (to.isBefore(from) || ChronoUnit.DAYS.between(from, to) >= 31) {
            throw invalidRange();
        }
        String callerFilter = admin ? filter : caller;
        return report(store.orElseThrow(), from, to, callerFilter);
    }

    /** @param callerFilter one caller, or null for everyone */
    static UsageResponse report(UsageStore store, LocalDate from, LocalDate to, String callerFilter) {
        List<UsageStore.Summary> groups = store.summarize(from, to, callerFilter);
        Map<String, Amounts> totals = new TreeMap<>();
        for (var group : groups) {
            if (group.currency() != null) {
                totals.merge(group.currency(), new Amounts(group.requests(), group.cost(), group.savedCost()),
                        Amounts::plus);
            }
        }
        return new UsageResponse(from, to, callerFilter, groups.stream().map(Item::from).toList(),
                totals.entrySet().stream().map(entry -> entry.getValue().total(entry.getKey())).toList());
    }

    @ExceptionHandler(GatewayError.class)
    ResponseEntity<Map<String, Map<String, String>>> error(GatewayError error) {
        return ResponseEntity.status(error.status()).body(Map.of("error",
                Map.of("message", error.getMessage(), "type", error.type(), "code", error.code())));
    }

    private static String callerId(HttpServletRequest request) {
        var headers = request.getHeaders("X-Caller-Id");
        if (headers.hasMoreElements()) {
            String id = headers.nextElement();
            if (!headers.hasMoreElements() && ChatRoutes.CALLER_ID.matcher(id).matches()) {
                return id;
            }
        }
        throw new GatewayError(401, "authentication_error", "invalid_caller_id", "Missing or invalid X-Caller-Id");
    }

    private static LocalDate parseDate(String value) {
        if (value == null || !value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw invalidRange();
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException ignored) {
            throw invalidRange();
        }
    }

    private static GatewayError invalidRange() {
        return GatewayError.invalid("invalid_date_range", "Provide an inclusive range of up to 31 days in YYYY-MM-DD format");
    }

    private static String amount(BigDecimal value) {
        return value == null ? null : value.setScale(8).toPlainString();
    }

    record UsageResponse(LocalDate from, LocalDate to, String callerId, List<Item> items, List<Total> totals) {
    }

    @Schema(name = "UsageItem")
    record Item(LocalDate date, String callerId, String provider, String model, String currency,
            long requests, long cacheHits, long failures, BigInteger promptTokens, BigInteger completionTokens,
            BigInteger totalTokens, String cost, String savedCost, long priceMissingRequests, long usageMissingRequests) {

        static Item from(UsageStore.Summary row) {
            return new Item(row.date(), row.callerId(), row.provider(), row.model(), row.currency(), row.requests(),
                    row.cacheHits(), row.failures(), row.promptTokens(), row.completionTokens(), row.totalTokens(),
                    amount(row.cost()), amount(row.savedCost()), row.priceMissingRequests(), row.usageMissingRequests());
        }
    }

    @Schema(name = "UsageTotal")
    record Total(String currency, long requests, String cost, String savedCost) {
    }

    private record Amounts(long requests, BigDecimal cost, BigDecimal savedCost) {

        Amounts plus(Amounts other) {
            return new Amounts(requests + other.requests, sum(cost, other.cost), sum(savedCost, other.savedCost));
        }

        Total total(String currency) {
            return new Total(currency, requests, amount(cost), amount(savedCost));
        }

        private static BigDecimal sum(BigDecimal first, BigDecimal second) {
            if (first == null) {
                return second;
            }
            return second == null ? first : first.add(second);
        }
    }
}
