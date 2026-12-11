package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.dao.DataAccessException;

final class CallerRateLimits {

    private static final Logger log = LoggerFactory.getLogger(CallerRateLimits.class);
    private static final DateTimeFormatter UTC_DAY = DateTimeFormatter.ofPattern("uuuuMMdd").withZone(ZoneOffset.UTC);

    private final RateLimitSettings settings;
    private final CallerRateLimiter counters;
    private final Clock clock;

    CallerRateLimits(RateLimitSettings settings, CallerRateLimiter counters, Clock clock) {
        this.settings = settings;
        this.counters = counters;
        this.clock = clock;
    }

    String initialStatus() {
        return settings.enabled() ? "allowed" : "disabled";
    }

    Decision check(String caller) {
        if (!settings.enabled()) {
            return Decision.pass("disabled", null);
        }
        Instant now = clock.instant();
        long minute = Math.floorDiv(now.getEpochSecond(), 60);
        String requestKey = settings.keyPrefix() + ":rl:req:" + caller + ":" + minute;
        String tokenKey = settings.keyPrefix() + ":rl:tok:" + caller + ":" + UTC_DAY.format(now);
        var limits = settings.forCaller(caller);
        int requestLimit = limits.requestsPerMinute();
        int tokenLimit = limits.tokensPerDay();
        CallerRateLimiter.Counters snapshot;
        try {
            snapshot = counters.check(requestKey, tokenKey, tokenLimit);
        } catch (DataAccessException error) {
            unavailable("check", error);
            return Decision.pass("unavailable", null);
        }
        if (snapshot.tokens() >= tokenLimit) {
            Instant midnight = now.truncatedTo(ChronoUnit.DAYS).plus(1, ChronoUnit.DAYS);
            return new Decision("quota_exceeded", null, requestLimit,
                    remaining(requestLimit, snapshot.requests()), 0, midnight.getEpochSecond() - now.getEpochSecond());
        }
        if (snapshot.requests() > requestLimit) {
            return new Decision("rate_limited", null, requestLimit, 0,
                    remaining(tokenLimit, snapshot.tokens()), 60 - Math.floorMod(now.getEpochSecond(), 60));
        }
        return Decision.pass("allowed", tokenKey);
    }

    long charge(Decision decision, long tokens) {
        if (decision.tokenKey() == null) {
            return 0;
        }
        try {
            counters.charge(decision.tokenKey(), tokens);
            return tokens;
        } catch (DataAccessException error) {
            unavailable("charge", error);
            return 0;
        }
    }

    private static int remaining(int limit, long used) {
        return (int) Math.max(0, limit - used);
    }

    private static void unavailable(String phase, DataAccessException error) {
        log.atWarn().addKeyValue("event", "rate_limit_unavailable").addKeyValue("phase", phase)
                .addKeyValue("exception", error.getClass().getSimpleName())
                .log("LLM gateway rate limiter unavailable");
    }

    record Decision(String status, String tokenKey, int requestLimit, int remainingRequests,
            int remainingTokens, long retryAfter) {

        static Decision pass(String status, String tokenKey) {
            return new Decision(status, tokenKey, 0, 0, 0, 0);
        }

        boolean rejected() {
            return retryAfter > 0;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Wiring {

        @Bean
        Clock rateLimitClock() {
            return Clock.systemUTC();
        }

        @Bean
        CallerRateLimits callerRateLimits(RateLimitSettings settings, ObjectProvider<CallerRateLimiter> counters,
                Clock rateLimitClock, ConfigurableEnvironment environment) {
            RateLimitSettings.validateCallerProperties(environment);
            return new CallerRateLimits(settings, counters.getIfAvailable(), rateLimitClock);
        }
    }
}
