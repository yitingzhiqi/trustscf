package io.github.yitingzhiqi.trustscf.llmgateway;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import tools.jackson.databind.JsonNode;

final class BillingUsage {

    private static final Logger log = LoggerFactory.getLogger(BillingUsage.class);
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(8);

    private final BillingSettings settings;
    private final UsageStore store;
    private final Executor writer;
    private final Clock clock;
    private final Map<ModelTarget, BillingSettings.Price> prices = new HashMap<>();
    private final Map<ModelTarget, Instant> warnings = new LinkedHashMap<>();

    BillingUsage(BillingSettings settings, UsageStore store, Executor writer, Clock clock) {
        this.settings = settings;
        this.store = store;
        this.writer = writer;
        this.clock = clock;
        for (var price : settings.prices()) {
            prices.put(ModelTarget.parse(price.model()), price);
        }
    }

    static BillingUsage disabled() {
        return new BillingUsage(new BillingSettings(false, 1, Set.of(), null), null, null, Clock.systemUTC());
    }

    UsageRecord prepare(String caller, String endpoint, String provider, String model, ModelTarget served,
            int status, JsonNode usage, String cache, ProxyService.Result result, long latencyMs) {
        // The proxy sets the requested target after validating the caller, body, and model.
        // Streaming validation and local throttling can still reject before a cache hit or routing result.
        if (!settings.enabled() || provider == null
                || (result == null && !cache.equals("hit") && (status == 400 || status == 429))) {
            return null;
        }
        int attempts = result == null ? 0 : result.attempts();
        if (result != null && !result.outcome().sent()) {
            served = null;
        }
        boolean success = status / 100 == 2;
        var tokens = success ? UsageRecord.Tokens.parse(usage) : UsageRecord.Tokens.ZERO;
        boolean usageMissing = tokens == UsageRecord.Tokens.MISSING;
        var price = prices.get(served);
        boolean priceMissing = success && served != null && price == null;
        Instant now = clock.instant();
        if (priceMissing) {
            warnMissingPrice(served, now);
        }
        boolean hit = cache.equals("hit");
        BigDecimal estimated = price == null || usageMissing || !success ? null : cost(tokens, price);
        BigDecimal cost = !success || hit ? ZERO : estimated;
        LocalDateTime created = LocalDateTime.ofInstant(now.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
        return new UsageRecord(UUID.randomUUID().toString(), created, created.toLocalDate(), caller,
                ChatRoutes.CHAT.equals(endpoint) ? "chat" : endpoint.substring(1),
                new ModelTarget(provider, model), served, status, cache, attempts, tokens, usageMissing,
                price == null ? null : price.currency(), price == null ? null : price.inputPerMillion(),
                price == null ? null : price.outputPerMillion(), cost, hit ? estimated : null, priceMissing, latencyMs);
    }

    void logFields(LoggingEventBuilder event, UsageRecord row) {
        if (settings.enabled()) {
            event.addKeyValue("cost", row == null ? null : row.cost())
                    .addKeyValue("currency", row == null ? null : row.currency())
                    .addKeyValue("priceMissing", row != null && row.priceMissing());
        }
    }

    void record(UsageRecord row) {
        if (row == null) {
            return;
        }
        try {
            writer.execute(() -> {
                try {
                    store.insert(row);
                } catch (RuntimeException error) {
                    log.atWarn().addKeyValue("event", "usage_record_failed")
                            .addKeyValue("exception", error.getClass().getSimpleName())
                            .log("LLM gateway usage write failed");
                }
            });
        } catch (RejectedExecutionException error) {
            log.atWarn().addKeyValue("event", "usage_dropped").log("LLM gateway usage writer rejected record");
        }
    }

    private static BigDecimal cost(UsageRecord.Tokens tokens, BillingSettings.Price price) {
        Long input = tokens.prompt();
        if (input == null && tokens.completion() == null) {
            input = tokens.total();
        }
        return amount(input, price.inputPerMillion()).add(amount(tokens.completion(), price.outputPerMillion()))
                .movePointLeft(6).setScale(8, RoundingMode.HALF_UP);
    }

    private static BigDecimal amount(Long tokens, BigDecimal rate) {
        return tokens == null ? BigDecimal.ZERO : rate.multiply(BigDecimal.valueOf(tokens));
    }

    private synchronized void warnMissingPrice(ModelTarget served, Instant now) {
        Instant cutoff = now.minusSeconds(60);
        var expiry = warnings.values().iterator();
        while (expiry.hasNext() && !expiry.next().isAfter(cutoff)) {
            expiry.remove();
        }
        if (warnings.putIfAbsent(served, now) == null) {
            log.atWarn().addKeyValue("event", "price_missing").addKeyValue("provider", served.provider())
                    .addKeyValue("model", served.model()).log("LLM gateway model price is missing");
        }
    }
}
