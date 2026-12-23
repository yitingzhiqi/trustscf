package io.github.yitingzhiqi.trustscf.llmgateway;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

final class UpstreamMetrics {

    enum Outcome {
        SUCCESS, HTTP_4XX, HTTP_429, HTTP_5XX, TIMEOUT, IO_ERROR, CIRCUIT_OPEN;

        String tag() {
            return name().toLowerCase(Locale.ROOT);
        }

        static Outcome of(ProxyService.Attempt attempt) {
            if (attempt.error() != null) {
                return switch (attempt.error().code()) {
                    case "circuit_open" -> CIRCUIT_OPEN;
                    case "upstream_timeout" -> TIMEOUT;
                    default -> IO_ERROR;
                };
            }
            int status = attempt.reply().status();
            if (status == 429) {
                return HTTP_429;
            }
            return switch (status / 100) {
                case 4 -> HTTP_4XX;
                case 5 -> HTTP_5XX;
                default -> SUCCESS;
            };
        }
    }

    private static final String[] FALLBACK_REASONS = {
        "provider_unavailable", "circuit_open", "upstream_429", "upstream_5xx", "upstream_timeout", "upstream_io",
        "upstream_arrears"
    };

    private final MeterRegistry meters;

    UpstreamMetrics(MeterRegistry meters, ChatRoutes routes) {
        this.meters = meters;
        routes.fallbackPairs().forEach(pair -> {
            for (String reason : FALLBACK_REASONS) {
                fallback(pair.from(), pair.to(), reason);
            }
        });
    }

    void registerBreaker(CircuitBreaker breaker) {
        Gauge.builder("llm.gateway.circuit.state", breaker, value -> switch (value.getState()) {
            case OPEN, FORCED_OPEN -> 1;
            case HALF_OPEN -> 2;
            default -> 0;
        }).tag("breaker", breaker.getName()).register(meters);
    }

    void record(String provider, String endpoint, Outcome outcome, long elapsedNanos) {
        meters.counter("llm.gateway.upstream.requests", "provider", provider,
                "endpoint", endpoint, "outcome", outcome.tag()).increment();
        Timer.builder("llm.gateway.upstream.latency")
                .tags("provider", provider, "endpoint", endpoint)
                .publishPercentileHistogram()
                .register(meters).record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    Counter fallback(String from, String to, String reason) {
        return meters.counter("llm.gateway.fallbacks", "from_provider", from, "to_provider", to, "reason", reason);
    }
}
