package io.github.yitingzhiqi.trustscf.llmgateway;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;

interface UsageStore {

    void insert(UsageRecord row);

    List<Summary> summarize(LocalDate from, LocalDate to, String callerId);

    List<OperationsController.CacheItem> summarizeCache(LocalDate from, LocalDate to);

    record Summary(LocalDate date, String callerId, String provider, String model, String currency,
            long requests, long cacheHits, long failures, BigInteger promptTokens, BigInteger completionTokens,
            BigInteger totalTokens, BigDecimal cost, BigDecimal savedCost, long priceMissingRequests,
            long usageMissingRequests) {
    }
}
