package io.github.yitingzhiqi.trustscf.riskagent.downstream;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.PostExchange;

/** Ledger anchor submission and on-chain verification. */
public interface LedgerApi {

    record AnchorBody(String businessKey, String hash) {
    }

    @PostExchange("/api/ledger/anchors")
    ResponseEntity<Void> anchor(@RequestBody AnchorBody body);

    /** @param status {@code MATCH}, {@code MISMATCH} or {@code NOT_ANCHORED} */
    record VerifyView(String status, String onChainHash) {
    }

    @GetExchange("/api/ledger/anchors/{businessKey}/verification")
    VerifyView verify(@PathVariable String businessKey, @RequestParam("hash") String hash);
}
