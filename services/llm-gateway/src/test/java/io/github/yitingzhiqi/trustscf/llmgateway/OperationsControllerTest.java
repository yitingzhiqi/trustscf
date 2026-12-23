package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.common.web.GlobalExceptionHandler;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class OperationsControllerTest {

    private static final String RANGE = "?from=2026-12-01&to=2026-12-31";

    private final UsageStore store = new UsageStore() {
        @Override
        public void insert(UsageRecord row) {
            throw new AssertionError("Reports cannot write records");
        }

        @Override
        public List<Summary> summarize(LocalDate from, LocalDate to, String callerId) {
            return List.of(new Summary(from, callerId == null ? "everyone" : callerId, "qwen", "qwen-plus", "CNY", 3,
                    1, 0, BigInteger.TEN, BigInteger.TWO, BigInteger.valueOf(12), new BigDecimal("0.00200000"), null,
                    0, 0));
        }

        @Override
        public List<OperationsController.CacheItem> summarizeCache(LocalDate from, LocalDate to) {
            return List.of(new OperationsController.CacheItem("knowledge", "chat", "qwen", "qwen-plus", 10, 3, 1, 2, 1,
                    1, 2, 1, BigInteger.valueOf(900)));
        }
    };
    private final MockMvc mvc = mvc(true, Optional.of(store));

    private static MockMvc mvc(boolean enabled, Optional<UsageStore> store) {
        return MockMvcBuilders.standaloneSetup(
                        new OperationsController(new BillingSettings(enabled, 1, null, Set.of("admin"), null), store))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private static MockHttpServletRequestBuilder as(String caller, String roles, String path) {
        var request = get("/api/llm-gateway/ops/" + path);
        if (caller != null) {
            request.header("X-Caller-Id", caller);
        }
        if (roles != null) {
            request.header("X-Caller-Roles", roles);
        }
        return request;
    }

    @ParameterizedTest
    @ValueSource(strings = {"usage", "cache"})
    void onlyOperatorsMayRead(String report) throws Exception {
        mvc.perform(as(null, "OPERATOR", report + RANGE)).andExpect(status().isUnauthorized());
        mvc.perform(as("bad id", "OPERATOR", report + RANGE)).andExpect(status().isUnauthorized());
        mvc.perform(as("BUYER-0001", null, report + RANGE)).andExpect(status().isForbidden());
        // An admin caller of /v1/usage is a service, not a person with the role.
        mvc.perform(as("admin", "BUYER,FUNDER", report + RANGE)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("COMMON.FORBIDDEN"));
        mvc.perform(as("ops-001", "BUYER, OPERATOR", report + RANGE)).andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "?from=2026-12-01", "?from=2026-12-01&to=2027-01-01", "?from=2026-12-02&to=2026-12-01",
        "?from=2026-02-30&to=2026-03-01", "?from=x&to=y"})
    void rejectsBadRangesWithAProblem(String query) throws Exception {
        for (String report : new String[]{"usage", "cache"}) {
            mvc.perform(as("ops-001", "OPERATOR", report + query)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("COMMON.BAD_REQUEST"));
        }
    }

    @Test
    void reportsCoverEveryCaller() throws Exception {
        mvc.perform(as("ops-001", "OPERATOR", "usage" + RANGE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].callerId").value("everyone"))
                .andExpect(jsonPath("$.totals[0].cost").value("0.00200000"));
        mvc.perform(as("ops-001", "OPERATOR", "cache" + RANGE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.from").value("2026-12-01"))
                .andExpect(jsonPath("$.items[0].hits").value(3))
                .andExpect(jsonPath("$.items[0].semanticHits").value(1))
                .andExpect(jsonPath("$.items[0].misses").value(2))
                .andExpect(jsonPath("$.items[0].savedTokens").value(900));
    }

    @Test
    void disabledBillingIs404() throws Exception {
        for (String report : new String[]{"usage", "cache"}) {
            mvc(false, Optional.empty()).perform(as("ops-001", "OPERATOR", report + RANGE))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("COMMON.NOT_FOUND"));
        }
    }
}
