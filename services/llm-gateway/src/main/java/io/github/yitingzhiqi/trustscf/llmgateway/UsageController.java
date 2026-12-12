package io.github.yitingzhiqi.trustscf.llmgateway;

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

@RestController
final class UsageController {

    private final BillingSettings settings;
    private final Optional<UsageStore> store;

    UsageController(BillingSettings settings, Optional<UsageStore> store) {
        this.settings = settings;
        this.store = store;
    }

    @GetMapping("/v1/usage")
    UsageResponse usage(HttpServletRequest request, @RequestParam(name = "from", required = false) String start,
            @RequestParam(name = "to", required = false) String end,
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
        List<UsageStore.Summary> groups = store.orElseThrow().summarize(from, to, callerFilter);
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

    record Item(LocalDate date, String callerId, String provider, String model, String currency,
            long requests, long cacheHits, long failures, BigInteger promptTokens, BigInteger completionTokens,
            BigInteger totalTokens, String cost, String savedCost, long priceMissingRequests, long usageMissingRequests) {

        static Item from(UsageStore.Summary row) {
            return new Item(row.date(), row.callerId(), row.provider(), row.model(), row.currency(), row.requests(),
                    row.cacheHits(), row.failures(), row.promptTokens(), row.completionTokens(), row.totalTokens(),
                    amount(row.cost()), amount(row.savedCost()), row.priceMissingRequests(), row.usageMissingRequests());
        }
    }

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
