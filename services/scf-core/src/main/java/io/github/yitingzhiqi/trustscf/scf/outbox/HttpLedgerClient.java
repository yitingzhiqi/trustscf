package io.github.yitingzhiqi.trustscf.scf.outbox;

import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.ledger.api.StateChangeRequest;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.service.annotation.PostExchange;

/**
 * {@link LedgerClient} over HTTP, using the ledger's state change and anchor endpoints.
 *
 * <p>Errors: 400, 409 and 422 carry a business code in the RFC 9457 body (common-web) and are final.
 * Everything else (connection refused, timeout, 5xx, 429, a 404 from a wrong base URL) is treated
 * as temporary. Retries preserve the request id for state changes and the key and hash for anchors.
 */
public class HttpLedgerClient implements LedgerClient {

    /** Declarative client of the ledger's accept API (ADR-005: RestClient + {@code @HttpExchange}). */
    public interface LedgerApi {

        record StateChangeBody(String businessKey, String requestId, ReceivableState from, ReceivableState to) {
        }

        record AnchorBody(String businessKey, String hash) {
        }

        /** The subset of the ledger's {@code MessageView} that scf-core needs. */
        record MessageView(long messageId, String status, Boolean duplicate) {
        }

        @PostExchange("/api/ledger/state-changes")
        MessageView recordStateChange(@RequestBody StateChangeBody body);

        @PostExchange("/api/ledger/anchors")
        MessageView anchor(@RequestBody AnchorBody body);
    }

    private static final Set<Integer> FINAL_STATUSES = Set.of(400, 409, 422);

    private final LedgerApi api;

    public HttpLedgerClient(LedgerApi api) {
        this.api = api;
    }

    @Override
    public long submitStateChange(StateChangeRequest request) {
        var body = new LedgerApi.StateChangeBody(request.businessKey().value(), request.requestId().value(),
                request.from(), request.to());
        return submit(() -> api.recordStateChange(body));
    }

    @Override
    public long submitAnchor(AnchorRequest request) {
        var body = new LedgerApi.AnchorBody(request.businessKey().value(), request.hash().toHex());
        return submit(() -> api.anchor(body));
    }

    private long submit(Supplier<LedgerApi.MessageView> send) {
        try {
            var view = send.get();
            if (view == null) {
                throw new LedgerUnavailableException("Ledger answered without a body", null);
            }
            return view.messageId();
        } catch (RestClientResponseException e) {
            if (FINAL_STATUSES.contains(e.getStatusCode().value())) {
                throw new LedgerRejectedException(errorCode(e), "Ledger refused the outbox event with HTTP "
                        + e.getStatusCode().value());
            }
            throw new LedgerUnavailableException("Ledger answered HTTP " + e.getStatusCode().value(), e);
        } catch (ResourceAccessException e) {
            throw new LedgerUnavailableException("Ledger not reachable: " + e.getMessage(), e);
        } catch (RestClientException e) {
            // For example an unreadable body: the ledger may be mid-deploy. Retry.
            throw new LedgerUnavailableException("Ledger call failed: " + e.getMessage(), e);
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
