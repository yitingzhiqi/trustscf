package io.github.yitingzhiqi.trustscf.reconcile.arbitration;

import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;
import java.util.Optional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.client.RestClientException;
import org.springframework.web.service.annotation.GetExchange;

/**
 * {@link LedgerVerifier} over the ledger's {@code GET /api/ledger/anchors/{key}/verification}.
 * Every failure (connection, timeout, any non-2xx, an unreadable body) becomes
 * {@link LedgerUnavailableException}: arbitration is a read, so the caller simply asks again later.
 */
public class HttpLedgerVerifier implements LedgerVerifier {

    /** Declarative client (ADR-005: RestClient + {@code @HttpExchange}). */
    public interface LedgerApi {

        /** The ledger's {@code VerifyView}. */
        record VerifyView(VerifyResult.Status status, String onChainHash) {
        }

        @GetExchange("/api/ledger/anchors/{businessKey}/verification")
        VerifyView verify(@PathVariable String businessKey, @RequestParam String hash);
    }

    private final LedgerApi api;

    public HttpLedgerVerifier(LedgerApi api) {
        this.api = api;
    }

    @Override
    public VerifyResult verify(BusinessKey businessKey, Digest hash) {
        LedgerApi.VerifyView view;
        try {
            view = api.verify(businessKey.value(), hash.toHex());
        } catch (RestClientException e) {
            throw new LedgerUnavailableException("Ledger verification failed: " + e.getMessage(), e);
        }
        if (view == null || view.status() == null) {
            throw new LedgerUnavailableException("Ledger answered without a verification result", null);
        }
        try {
            Optional<Digest> onChain = Optional.ofNullable(view.onChainHash()).map(Digest::ofHex);
            return new VerifyResult(view.status(), onChain);
        } catch (IllegalArgumentException e) {
            throw new LedgerUnavailableException("Ledger answered an inconsistent verification result", e);
        }
    }
}
