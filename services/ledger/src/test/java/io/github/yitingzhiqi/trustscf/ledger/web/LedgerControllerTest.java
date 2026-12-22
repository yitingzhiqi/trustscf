package io.github.yitingzhiqi.trustscf.ledger.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.common.web.GlobalExceptionHandler;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerService;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerCommandService;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerCommandService.Accepted;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Kind;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Status;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** HTTP mapping only: status codes, body shape, input checks. Persistence is covered by LedgerServiceIT. */
class LedgerControllerTest {

    private static final String HASH = Digest.sha256("doc".getBytes(StandardCharsets.UTF_8)).toHex();

    private final LedgerCommandService commands = mock(LedgerCommandService.class);
    private final LedgerService ledger = mock(LedgerService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new LedgerController(commands, ledger))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    private static LedgerMessage anchor(Status status) {
        boolean done = status == Status.SUCCEEDED;
        return new LedgerMessage(7, Kind.ANCHOR, "DOC-1", HASH, null, null, null, status, 1, Instant.EPOCH,
                done ? null : "LEDGER.CHAIN_UNAVAILABLE", null, done ? "0xabc" : null, done ? 3L : null,
                done ? true : null, Instant.EPOCH, Instant.EPOCH);
    }

    private static String anchorJson(String key, String hash) {
        return "{\"businessKey\":\"" + key + "\",\"hash\":\"" + hash + "\"}";
    }

    @Test
    void writtenAnchorAnswers200WithTheReceipt() throws Exception {
        when(commands.anchor(any())).thenReturn(new Accepted(anchor(Status.SUCCEEDED), false));

        mvc.perform(post("/api/ledger/anchors").contentType(MediaType.APPLICATION_JSON).content(anchorJson("DOC-1", HASH)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messageId").value(7))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.txHash").value("0xabc"))
                .andExpect(jsonPath("$.applied").value(true))
                .andExpect(jsonPath("$.duplicate").value(false));
    }

    @Test
    void pendingAnchorAnswers202() throws Exception {
        when(commands.anchor(any())).thenReturn(new Accepted(anchor(Status.PENDING), false));

        mvc.perform(post("/api/ledger/anchors").contentType(MediaType.APPLICATION_JSON).content(anchorJson("DOC-1", HASH)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.lastErrorCode").value("LEDGER.CHAIN_UNAVAILABLE"));
    }

    @Test
    void invalidInputIs400AndNeverReachesTheService() throws Exception {
        for (String body : new String[] {
                anchorJson("DOC-1", "0".repeat(64)),           // reserved all-zero hash
                anchorJson("DOC-1", "xyz"),                    // not hex
                anchorJson("name with spaces", HASH),          // free text is not a business key
                anchorJson("K".repeat(129), HASH),             // too long
                "{\"businessKey\":\"DOC-1\"}"}) {
            mvc.perform(post("/api/ledger/anchors").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("COMMON.VALIDATION_FAILED"));
        }
        mvc.perform(post("/api/ledger/state-changes").contentType(MediaType.APPLICATION_JSON).content(
                        "{\"businessKey\":\"RCV-1\",\"requestId\":\"r1\",\"from\":\"NONE\",\"to\":\"NONE\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/ledger/state-changes").contentType(MediaType.APPLICATION_JSON).content(
                        "{\"businessKey\":\"RCV-1\",\"requestId\":\"r1\",\"from\":\"NONE\",\"to\":\"PAID\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(commands);
    }

    @Test
    void readsAnswer503WhileTheChainIsDown() throws Exception {
        when(ledger.verifyHash(any(), any())).thenThrow(new LedgerUnavailableException("down", null));
        when(ledger.queryHistory(any())).thenThrow(new LedgerUnavailableException("down", null));

        mvc.perform(get("/api/ledger/anchors/DOC-1/verification").param("hash", HASH))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("LEDGER.CHAIN_UNAVAILABLE"));
        mvc.perform(get("/api/ledger/history/DOC-1"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void messageListNeedsAKnownStatus() throws Exception {
        mvc.perform(get("/api/ledger/internal/messages").param("status", "LOST"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void messageEndpointsLiveOnlyUnderTheInternalPrefixTheGatewayDenies() throws Exception {
        // gateway-edge answers 403 for /api/*/internal/** (ADR-0010). Outside it only the role-checked
        // /api/ledger/ops endpoints exist (LedgerOperationsControllerTest).
        mvc.perform(post("/api/ledger/messages/1/replay")).andExpect(status().isNotFound());
        mvc.perform(post("/api/ledger/internal/messages/1/replay")).andExpect(status().isNotFound());
        mvc.perform(get("/api/ledger/messages").param("status", "DEAD")).andExpect(status().isNotFound());
        mvc.perform(get("/api/ledger/messages/1")).andExpect(status().isNotFound());
        verifyNoInteractions(commands);
    }

    @Test
    void stateNamesTravelAsEnumNames() throws Exception {
        var message = new LedgerMessage(8, Kind.STATE_CHANGE, "RCV-1", null, "r1", ReceivableState.NONE,
                ReceivableState.CREATED, Status.SUCCEEDED, 1, Instant.EPOCH, null, null, "0x1", 1L, true,
                Instant.EPOCH, Instant.EPOCH);
        when(commands.recordStateChange(any())).thenReturn(new Accepted(message, true));

        mvc.perform(post("/api/ledger/state-changes").contentType(MediaType.APPLICATION_JSON).content(
                        "{\"businessKey\":\"RCV-1\",\"requestId\":\"r1\",\"from\":\"NONE\",\"to\":\"CREATED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.from").value("NONE"))
                .andExpect(jsonPath("$.to").value("CREATED"))
                .andExpect(jsonPath("$.duplicate").value(true));
    }
}
