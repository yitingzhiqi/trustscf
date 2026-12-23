package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class UsageControllerTest {

    private static final LocalDate DATE = LocalDate.of(2026, 12, 11);

    private final UsageStore store = new UsageStore() {
        @Override
        public void insert(UsageRecord row) {
            throw new AssertionError("Usage queries cannot write records");
        }

        @Override
        public List<OperationsController.CacheItem> summarizeCache(LocalDate from, LocalDate to) {
            throw new AssertionError("Not part of /v1/usage");
        }

        @Override
        public List<Summary> summarize(LocalDate from, LocalDate to, String callerId) {
            assertThat(from).isEqualTo(LocalDate.of(2026, 12, 1));
            assertThat(to).isEqualTo(DATE);
            return List.of(row("alice", "CNY", "0.00200000", null),
                            row("alice", "CNY", null, "0.00300000"), row("bob", "USD", null, null),
                            row("bob", null, "0.00000000", null)).stream()
                    .filter(group -> callerId == null || callerId.equals(group.callerId()))
                    .toList();
        }
    };
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(
            new UsageController(new BillingSettings(true, 1, null, Set.of("ops"), null), Optional.of(store))).build();

    @Test
    void restrictsNormalCallersAndValidatesHeader() throws Exception {
        mvc.perform(get("/v1/usage"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("invalid_caller_id"));
        mvc.perform(get("/v1/usage").header("X-Caller-Id", "alice", "ops"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/v1/usage").header("X-Caller-Id", "alice").param("callerId", "bob"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("forbidden"));
        mvc.perform(get("/v1/usage?from=2026-12-01&to=2026-12-11").header("X-Caller-Id", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.callerId").value("alice"))
                .andExpect(jsonPath("$.items.length()").value(2));
    }

    @Test
    void adminCanFilterOrListEveryoneAndTotalsPreserveNullAmounts() throws Exception {
        mvc.perform(get("/v1/usage?from=2026-12-01&to=2026-12-11&callerId=bob").header("X-Caller-Id", "ops"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.callerId").value("bob"))
                .andExpect(jsonPath("$.items.length()").value(2));
        var response = mvc.perform(get("/v1/usage?from=2026-12-01&to=2026-12-11").header("X-Caller-Id", "ops"))
                .andExpect(status().isOk()).andReturn().getResponse();
        var body = FakeUpstream.JSON.readTree(response.getContentAsByteArray());
        assertThat(body.path("callerId").isNull()).isTrue();
        assertThat(body.path("items").size()).isEqualTo(4);
        assertThat(body.at("/items/2/usageMissingRequests").longValue()).isEqualTo(1);
        assertThat(body.at("/items/2/cost").isNull()).isTrue();
        assertThat(body.path("totals").size()).isEqualTo(2);
        assertThat(body.at("/totals/0/currency").stringValue()).isEqualTo("CNY");
        assertThat(body.at("/totals/0/requests").longValue()).isEqualTo(2);
        assertThat(body.at("/totals/0/cost").stringValue()).isEqualTo("0.00200000");
        assertThat(body.at("/totals/0/savedCost").stringValue()).isEqualTo("0.00300000");
        assertThat(body.at("/totals/1/currency").stringValue()).isEqualTo("USD");
        assertThat(body.at("/totals/1/cost").isNull()).isTrue();
        assertThat(body.at("/totals/1/savedCost").isNull()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
        "2026-02-30, 2026-03-01",
        "2026-12-11, 2026-12-10",
        "2026-12-01, 2027-01-01",
        "2026-12-1, 2026-12-11"
    })
    void rejectsInvalidDateRanges(String from, String to) throws Exception {
        mvc.perform(get("/v1/usage").header("X-Caller-Id", "alice").param("from", from).param("to", to))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"))
                .andExpect(jsonPath("$.error.code").value("invalid_date_range"));
    }

    private static UsageStore.Summary row(String caller, String currency, String cost, String savedCost) {
        return new UsageStore.Summary(DATE, caller, "qwen", "qwen-plus", currency, 1, 0, 0,
                BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO,
                cost == null ? null : new BigDecimal(cost), savedCost == null ? null : new BigDecimal(savedCost),
                0, cost == null ? 1 : 0);
    }
}
