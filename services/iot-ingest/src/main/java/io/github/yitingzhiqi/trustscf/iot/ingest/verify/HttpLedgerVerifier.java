package io.github.yitingzhiqi.trustscf.iot.ingest.verify;

import org.springframework.web.client.RestClient;

/** {@code GET /api/ledger/anchors/{businessKey}/verification?hash=} on the ledger service (T102). */
final class HttpLedgerVerifier implements LedgerVerifier {

    private final RestClient client;

    HttpLedgerVerifier(RestClient client) {
        this.client = client;
    }

    @Override
    public Outcome verify(String businessKey, String hexHash) {
        Outcome outcome = client.get()
                .uri("/api/ledger/anchors/{key}/verification?hash={hash}", businessKey, hexHash)
                .retrieve()
                .body(Outcome.class);
        if (outcome == null || outcome.status() == null) {
            throw new IllegalStateException("ledger returned no verification result");
        }
        return outcome;
    }
}
