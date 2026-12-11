package io.github.yitingzhiqi.trustscf.llmgateway;

/** Shared counters for the caller's fixed windows. */
interface CallerRateLimiter {

    Counters check(String requestKey, String tokenKey, int tokenLimit);

    void charge(String tokenKey, long tokens);

    record Counters(long requests, long tokens) {
    }
}
