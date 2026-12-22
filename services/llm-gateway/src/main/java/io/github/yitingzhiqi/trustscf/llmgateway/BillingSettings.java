package io.github.yitingzhiqi.trustscf.llmgateway;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties("trustscf.llm-gateway.billing")
record BillingSettings(@DefaultValue("true") boolean enabled,
        @DefaultValue("10000") int queueCapacity, Spool spool, Set<String> adminCallers, List<Price> prices) {

    BillingSettings {
        if (queueCapacity <= 0) {
            throw new IllegalArgumentException("billing.queue-capacity must be positive");
        }
        spool = spool == null ? new Spool(null, null) : spool;
        adminCallers = adminCallers == null ? Set.of() : Set.copyOf(adminCallers);
        prices = prices == null ? List.of() : List.copyOf(prices);
        var models = new HashSet<ModelTarget>();
        for (int index = 0; index < prices.size(); index++) {
            if (!models.add(prices.get(index).target(index))) {
                throw Price.invalid(index, "model", "duplicates a previous model");
            }
        }
    }

    /** Where usage rows wait on disk while MySQL is unavailable. Each gateway needs its own directory. */
    record Spool(String directory, DataSize maxSize) {

        Spool {
            directory = directory == null || directory.isBlank()
                    ? System.getProperty("java.io.tmpdir") + "/trustscf-llm-gateway-usage" : directory;
            maxSize = maxSize == null ? DataSize.ofMegabytes(32) : maxSize;
            if (maxSize.toBytes() <= 0) {
                throw new IllegalArgumentException("billing.spool.max-size must be positive");
            }
        }
    }

    record Price(String model, String currency, BigDecimal inputPerMillion, BigDecimal outputPerMillion) {

        ModelTarget target(int index) {
            ModelTarget target = ModelTarget.parse(model);
            if (target == null || !target.supported() || model.indexOf('*') >= 0) {
                throw invalid(index, "model", "must use a supported provider and an exact model name");
            }
            if (currency == null || !currency.matches("[A-Z]{3}")) {
                throw invalid(index, "currency", "must be three uppercase letters");
            }
            validateAmount(index, "input-per-million", inputPerMillion);
            validateAmount(index, "output-per-million", outputPerMillion);
            return target;
        }

        private static void validateAmount(int index, String property, BigDecimal value) {
            if (value == null || value.signum() < 0) {
                throw invalid(index, property, "must be non-negative");
            }
            BigDecimal normalized = value.stripTrailingZeros();
            if (normalized.scale() > 6 || (long) normalized.precision() - normalized.scale() > 12) {
                throw invalid(index, property, "must fit DECIMAL(18,6)");
            }
        }

        static IllegalArgumentException invalid(int index, String property, String message) {
            return new IllegalArgumentException("billing.prices[" + index + "]." + property + " " + message);
        }
    }
}
