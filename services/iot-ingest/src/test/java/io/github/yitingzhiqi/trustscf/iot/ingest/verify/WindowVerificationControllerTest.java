package io.github.yitingzhiqi.trustscf.iot.ingest.verify;

import static io.github.yitingzhiqi.trustscf.iot.ingest.verify.BatchFileTest.LINE_1;
import static io.github.yitingzhiqi.trustscf.iot.ingest.verify.BatchFileTest.LINE_2;
import static io.github.yitingzhiqi.trustscf.iot.ingest.verify.BatchFileTest.LINE_3;
import static io.github.yitingzhiqi.trustscf.iot.ingest.verify.BatchFileTest.ROOT;
import static io.github.yitingzhiqi.trustscf.iot.ingest.verify.BatchFileTest.file;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.common.web.GlobalExceptionHandler;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

/** The verification endpoint over a mocked ledger HTTP API. */
class WindowVerificationControllerTest {

    private final RestClient.Builder builder = RestClient.builder().baseUrl("http://ledger:8080");
    private final MockRestServiceServer ledger = MockRestServiceServer.bindTo(builder).build();

    private MockMvc mvc(OriginalStore store) {
        var verifier = new WindowVerifier("dev", WindowVerifierTest.repository("08:00"), store,
                new HttpLedgerVerifier(builder.build()));
        return MockMvcBuilders.standaloneSetup(new WindowVerificationController(verifier))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void answersWithTheReportAndAsksTheLedgerForTheRecomputedRoot() throws Exception {
        ledger.expect(requestTo("http://ledger:8080/api/ledger/anchors/IOT%3Adev%3ABATCH-00000%3A20261209T0800Z/verification?hash="
                        + ROOT))
                .andRespond(withSuccess("{\"status\":\"MATCH\",\"onChainHash\":\"" + ROOT + "\"}",
                        MediaType.APPLICATION_JSON));

        mvc(key -> Optional.of(file(LINE_1, LINE_2, LINE_3)))
                .perform(get("/api/iot/batches/BATCH-00000/windows/20261209T0800Z/verification"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("MATCH"))
                .andExpect(jsonPath("$.anchorKey").value("IOT:dev:BATCH-00000:20261209T0800Z"))
                .andExpect(jsonPath("$.recomputedRoot").value(ROOT))
                .andExpect(jsonPath("$.onChainRoot").value(ROOT))
                .andExpect(jsonPath("$.readings").value(3));
        ledger.verify();
    }

    @Test
    void badInputIs400AndAnUnknownWindow404() throws Exception {
        var mvc = mvc(key -> Optional.empty());
        mvc.perform(get("/api/iot/batches/BATCH 0/windows/20261209T0800Z/verification"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IOT.INVALID_BATCH_ID"));
        mvc.perform(get("/api/iot/batches/BATCH-00000/windows/2026-12-09/verification"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IOT.INVALID_WINDOW"));
        mvc.perform(get("/api/iot/batches/BATCH-00000/windows/20261209T0900Z/verification"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("IOT.WINDOW_NOT_FOUND"));
    }

    @Test
    void unconfiguredStorageOrADownLedgerIs503WithoutDetails() throws Exception {
        mvc(key -> {
            throw new IllegalStateException("S3_ENDPOINT is not set");
        }).perform(get("/api/iot/batches/BATCH-00000/windows/20261209T0800Z/verification"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("IOT.VERIFY_UNAVAILABLE"));

        ledger.expect(requestTo(org.hamcrest.Matchers.startsWith("http://ledger:8080/api/ledger/anchors/")))
                .andRespond(withServerError());
        mvc(key -> Optional.of(file(LINE_1)))
                .perform(get("/api/iot/batches/BATCH-00000/windows/20261209T0800Z/verification"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("IOT.VERIFY_UNAVAILABLE"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("ledger:8080"))));
    }
}
