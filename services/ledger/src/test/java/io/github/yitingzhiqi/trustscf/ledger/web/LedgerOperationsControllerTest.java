package io.github.yitingzhiqi.trustscf.ledger.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.common.web.GlobalExceptionHandler;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Kind;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Status;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessageOperations;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessageOperations.Detail;
import io.github.yitingzhiqi.trustscf.ledger.outbox.MessageOperationLog.Action;
import io.github.yitingzhiqi.trustscf.ledger.outbox.MessageOperationLog.OperatorAction;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Who gets in, defaults and body shape of the operator endpoints (T615). */
class LedgerOperationsControllerTest {

    private static final String BASE = "/api/ledger/ops/messages";
    private static final String REASON = "{\"reason\":\"entered twice\"}";

    private final LedgerMessageOperations operations = mock(LedgerMessageOperations.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new LedgerOperationsController(operations))
            .setCustomArgumentResolvers(new OperatorConfiguration.OperatorArgumentResolver())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    private static List<MockHttpServletRequestBuilder> everyEndpoint() {
        return List.of(get(BASE), get(BASE + "/7"), post(BASE + "/7/replay"),
                post(BASE + "/7/discard").contentType("application/json").content(REASON));
    }

    private static MockHttpServletRequestBuilder asOperator(MockHttpServletRequestBuilder request) {
        return request.header("X-Caller-Id", "ops-1").header("X-Caller-Roles", "FUNDER,OPERATOR");
    }

    private static LedgerMessage dead() {
        return new LedgerMessage(7, Kind.ANCHOR, "DOC-1", "ab", null, null, null, Status.DEAD, 10, Instant.EPOCH,
                "LEDGER.CHAIN_UNAVAILABLE", "connection refused", null, null, null, Instant.EPOCH, Instant.EPOCH);
    }

    @Test
    void everyoneButAnOperatorIsRefusedOnEveryEndpoint() throws Exception {
        for (String roles : new String[] {"", "FUNDER,BUYER,SUPPLIER,RISK_AGENT", "operator", "OPERATORS"}) {
            for (var request : everyEndpoint()) {
                mvc.perform(request.header("X-Caller-Id", "someone").header("X-Caller-Roles", roles))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.code").value("COMMON.FORBIDDEN"));
            }
        }
        for (var request : everyEndpoint()) {
            mvc.perform(request.header("X-Caller-Id", "someone")).andExpect(status().isForbidden());
        }
        for (var request : everyEndpoint()) {
            mvc.perform(request.header("X-Caller-Roles", "OPERATOR")).andExpect(status().isUnauthorized());
        }
        verifyNoInteractions(operations);
    }

    @Test
    void listShowsFailedAndDeadByDefault() throws Exception {
        when(operations.list(any(), anyLong(), anyInt())).thenReturn(List.of(dead()));

        mvc.perform(asOperator(get(BASE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].messageId").value(7))
                .andExpect(jsonPath("$[0].status").value("DEAD"));

        verify(operations).list(Set.of(Status.FAILED, Status.DEAD), 0, 50);
    }

    @Test
    void replayAndDiscardCarryTheOperatorAndReturnTheHistory() throws Exception {
        var action = new OperatorAction(Action.DISCARD, "ops-1", "entered twice", Status.DEAD,
                "LEDGER.CHAIN_UNAVAILABLE", Instant.EPOCH);
        when(operations.replay(7, "ops-1")).thenReturn(new Detail(dead(), List.of()));
        when(operations.discard(7, "ops-1", "entered twice")).thenReturn(new Detail(dead(), List.of(action)));

        mvc.perform(asOperator(post(BASE + "/7/replay")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message.messageId").value(7))
                .andExpect(jsonPath("$.lastError").value("connection refused"));
        mvc.perform(asOperator(post(BASE + "/7/discard")).contentType("application/json").content(REASON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.actions[0].operatorId").value("ops-1"))
                .andExpect(jsonPath("$.actions[0].reason").value("entered twice"))
                .andExpect(jsonPath("$.actions[0].fromStatus").value("DEAD"));
    }

    @Test
    void discardNeedsAReasonAndListAKnownStatus() throws Exception {
        for (String body : new String[] {"{}", "{\"reason\":\" \"}", "{\"reason\":\"" + "x".repeat(201) + "\"}"}) {
            mvc.perform(asOperator(post(BASE + "/7/discard")).contentType("application/json").content(body))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(asOperator(get(BASE)).param("status", "LOST")).andExpect(status().isBadRequest());
        mvc.perform(asOperator(get(BASE)).param("limit", "501")).andExpect(status().isBadRequest());
        verifyNoInteractions(operations);
    }
}
