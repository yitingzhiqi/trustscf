package io.github.yitingzhiqi.trustscf.riskagent.downstream;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.service.annotation.GetExchange;

/** ledger's read endpoint the agent uses: is this hash what is anchored under this key? */
public interface LedgerApi {

    /** @param status {@code MATCH}, {@code MISMATCH} or {@code NOT_ANCHORED} */
    record VerifyView(String status, String onChainHash) {
    }

    @GetExchange("/api/ledger/anchors/{businessKey}/verification")
    VerifyView verify(@PathVariable String businessKey, @RequestParam("hash") String hash);
}
