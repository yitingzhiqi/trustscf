package io.github.yitingzhiqi.trustscf.recondatagen;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The ledger and reconcile calls the generator makes, on the JDK HTTP client. */
final class Http implements Datagen.Ledger, Datagen.Reconcile {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int CHUNK = 200;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final URI ledgerUrl;
    private final URI reconcileUrl;

    Http(URI ledgerUrl, URI reconcileUrl) {
        this.ledgerUrl = ledgerUrl;
        this.reconcileUrl = reconcileUrl;
    }

    /** POST /api/ledger/anchors. 200 (on chain) and 202 (queued in the ledger's message table) both count. */
    @Override
    public String anchor(ReconDocument d) {
        var body = Map.of("businessKey", d.businessKey(), "hash", DocumentHashing.hash(d).toHex());
        var response = send(ledgerUrl.resolve("/api/ledger/anchors"), body);
        if (response.statusCode() != 200 && response.statusCode() != 202) {
            throw new IllegalStateException("Ledger refused anchor " + d.businessKey() + ": HTTP "
                    + response.statusCode() + " " + response.body()
                    + (response.statusCode() == 409 ? " (same batch generated before with other options? use"
                            + " another --batch)" : ""));
        }
        return JSON.readTree(response.body()).path("status").asString();
    }

    @Override
    public Set<String> existing(String batchNo) {
        var request = HttpRequest.newBuilder(
                        reconcileUrl.resolve("/api/reconcile/batches/" + encode(batchNo) + "/documents"))
                .timeout(Duration.ofSeconds(30)).GET().build();
        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("Cannot reach " + reconcileUrl + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while calling " + reconcileUrl, e);
        }
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Reconcile listing failed: HTTP " + response.statusCode());
        }
        Set<String> keys = new HashSet<>();
        for (JsonNode d : JSON.readTree(response.body())) {
            keys.add(d.path("docType").asString() + ":" + d.path("docNo").asString() + ":"
                    + d.path("contentHash").asString());
        }
        return keys;
    }

    @Override
    public int submit(String batchNo, List<ReconDocument> docs) {
        int created = 0;
        for (int from = 0; from < docs.size(); from += CHUNK) {
            var chunk = docs.subList(from, Math.min(docs.size(), from + CHUNK)).stream().map(Http::body).toList();
            var response = send(reconcileUrl.resolve("/api/reconcile/batches/" + encode(batchNo) + "/documents"),
                    Map.of("documents", chunk));
            if (response.statusCode() != 200 && response.statusCode() != 201) {
                throw new IllegalStateException("Reconcile refused documents: HTTP " + response.statusCode() + " "
                        + response.body());
            }
            for (JsonNode stored : JSON.readTree(response.body())) {
                created += stored.path("created").asBoolean() ? 1 : 0;
            }
        }
        return created;
    }

    @Override
    public JsonNode run(String batchNo) {
        var response = send(reconcileUrl.resolve("/api/reconcile/batches/" + encode(batchNo) + "/runs"), null);
        if (response.statusCode() != 200 && response.statusCode() != 201) {
            throw new IllegalStateException("Reconcile run failed: HTTP " + response.statusCode() + " "
                    + response.body());
        }
        return JSON.readTree(response.body());
    }

    static Map<String, Object> body(ReconDocument d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("docType", d.docType().name());
        m.put("docNo", d.docNo());
        m.put("sourceParty", d.sourceParty().name());
        m.put("orderNo", d.orderNo());
        m.put("invoiceNo", d.invoiceNo());
        m.put("quantity", d.quantity());
        m.put("amount", d.amount() == null ? null : d.amount().toPlainString());
        m.put("currency", d.currency());
        m.put("issuedOn", d.issuedOn() == null ? null : d.issuedOn().toString());
        return m;
    }

    private HttpResponse<String> send(URI uri, Object body) {
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build();
        try {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("Cannot reach " + uri + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while calling " + uri, e);
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
