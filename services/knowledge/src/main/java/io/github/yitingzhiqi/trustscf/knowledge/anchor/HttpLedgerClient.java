package io.github.yitingzhiqi.trustscf.knowledge.anchor;

import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.PostExchange;

/**
 * {@link LedgerClient} over the ledger's HTTP API (T102): {@code POST /api/ledger/anchors} and
 * {@code GET /api/ledger/anchors/{key}/verification}.
 *
 * <p>Errors: 400, 409 and 422 carry a business code in the RFC 9457 body (common-web) and are final.
 * Everything else (connection refused, timeout, 5xx, 429, a 404 from a wrong base URL, an unreadable body)
 * is temporary and becomes {@link LedgerUnavailableException}.
 */
public class HttpLedgerClient implements LedgerClient {

    /** Declarative client of the ledger (ADR-005: RestClient + {@code @HttpExchange}). */
    public interface LedgerApi {

        record AnchorBody(String businessKey, String hash) {
        }

        /** The subset of the ledger's {@code MessageView} that knowledge needs. */
        record MessageView(long messageId, String status, Boolean duplicate) {
        }

        /** The ledger's {@code VerifyView}. */
        record VerifyView(VerifyResult.Status status, String onChainHash) {
        }

        @PostExchange("/api/ledger/anchors")
        MessageView anchor(@RequestBody AnchorBody body);

        @GetExchange("/api/ledger/anchors/{businessKey}/verification")
        VerifyView verify(@PathVariable String businessKey, @RequestParam String hash);
    }

    private static final Set<Integer> FINAL_STATUSES = Set.of(400, 409, 422);

    private final LedgerApi api;

    public HttpLedgerClient(LedgerApi api) {
        this.api = api;
    }

    @Override
    public long submitAnchor(AnchorRequest request) {
        LedgerApi.MessageView view;
        try {
            view = api.anchor(new LedgerApi.AnchorBody(request.businessKey().value(), request.hash().toHex()));
        } catch (RestClientResponseException e) {
            if (FINAL_STATUSES.contains(e.getStatusCode().value())) {
                throw new LedgerRejectedException(errorCode(e), "Ledger refused the anchor with HTTP "
                        + e.getStatusCode().value());
            }
            throw new LedgerUnavailableException("Ledger answered HTTP " + e.getStatusCode().value(), e);
        } catch (RestClientException e) {
            throw new LedgerUnavailableException("Ledger call failed: " + e.getMessage(), e);
        }
        if (view == null) {
            throw new LedgerUnavailableException("Ledger answered without a body", null);
        }
        return view.messageId();
    }

    @Override
    public VerifyResult verify(BusinessKey key, Digest hash) {
        LedgerApi.VerifyView view;
        try {
            view = api.verify(key.value(), hash.toHex());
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

    private static String errorCode(RestClientResponseException e) {
        try {
            ProblemDetail problem = e.getResponseBodyAs(ProblemDetail.class);
            Map<String, Object> properties = problem == null ? null : problem.getProperties();
            Object code = properties == null ? null : properties.get("code");
            return code == null ? "HTTP_" + e.getStatusCode().value() : code.toString();
        } catch (RuntimeException unreadable) {
            return "HTTP_" + e.getStatusCode().value();
        }
    }
}
