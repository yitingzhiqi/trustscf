package io.github.yitingzhiqi.trustscf.flink.iot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.Serializable;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link LedgerClient} over the JDK HTTP client. Retries transport errors, 429 and 5xx with doubling
 * back-off, then throws {@link LedgerClient.LedgerUnavailableException}; every call is idempotent on the
 * ledger side, so a retry after a timeout is safe. Any other 4xx is final.
 */
public final class HttpLedgerClient implements LedgerClient {

    private static final Logger LOG = LoggerFactory.getLogger(HttpLedgerClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final String HASH_CONFLICT = "LEDGER.HASH_CONFLICT";

    private final Config config;
    private final HttpClient http;

    public HttpLedgerClient(Config config) {
        this.config = config;
        this.http = HttpClient.newBuilder().connectTimeout(config.timeout()).build();
    }

    public static ClientFactory<LedgerClient> factory(Config config) {
        return () -> new HttpLedgerClient(config);
    }

    @Override
    public AnchorOutcome anchor(String businessKey, String hashHex) {
        String body = MAPPER.createObjectNode().put("businessKey", businessKey).put("hash", hashHex).toString();
        HttpRequest request = HttpRequest.newBuilder(URI.create(config.baseUrl() + "/api/ledger/anchors"))
                .timeout(config.timeout())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        Answer answer = send(request);
        JsonNode json = answer.json();
        if (answer.status() == 200 || answer.status() == 202) {
            String status = json.path("status").asText();
            Long messageId = json.hasNonNull("messageId") ? json.get("messageId").asLong() : null;
            String txHash = json.hasNonNull("txHash") ? json.get("txHash").asText() : null;
            String error = json.hasNonNull("lastErrorCode") ? json.get("lastErrorCode").asText() : null;
            return switch (status) {
                case "SUCCEEDED" -> new AnchorOutcome(AnchorOutcome.Status.SUCCEEDED, messageId, txHash, null);
                case "PENDING" -> new AnchorOutcome(AnchorOutcome.Status.PENDING, messageId, null, error);
                case "DEAD" -> new AnchorOutcome(AnchorOutcome.Status.DEAD, messageId, null, error);
                case "FAILED" -> new AnchorOutcome(HASH_CONFLICT.equals(error)
                        ? AnchorOutcome.Status.CONFLICT : AnchorOutcome.Status.REJECTED, messageId, null, error);
                default -> new AnchorOutcome(AnchorOutcome.Status.REJECTED, messageId, null, "UNKNOWN_STATUS");
            };
        }
        String code = json.path("code").asText("HTTP_" + answer.status());
        return new AnchorOutcome(HASH_CONFLICT.equals(code)
                ? AnchorOutcome.Status.CONFLICT : AnchorOutcome.Status.REJECTED, null, null, code);
    }

    @Override
    public VerifyOutcome verify(String businessKey, String hashHex) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(config.baseUrl() + "/api/ledger/anchors/"
                        + businessKey + "/verification?hash=" + hashHex))
                .timeout(config.timeout())
                .header("Accept", "application/json")
                .GET()
                .build();
        Answer answer = send(request);
        if (answer.status() != 200) {
            throw new IllegalStateException("Ledger refused the verification: HTTP " + answer.status() + " "
                    + answer.json().path("code").asText());
        }
        JsonNode json = answer.json();
        String onChain = json.hasNonNull("onChainHash") ? json.get("onChainHash").asText() : null;
        return new VerifyOutcome(VerifyOutcome.Status.valueOf(json.path("status").asText()), onChain);
    }

    private Answer send(HttpRequest request) {
        Duration backoff = config.initialBackoff();
        Exception last = null;
        for (int attempt = 1; attempt <= config.maxAttempts(); attempt++) {
            try {
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                int status = response.statusCode();
                if (status != 429 && status < 500) {
                    return new Answer(status, parse(response.body()));
                }
                last = new IOException("HTTP " + status);
            } catch (IOException e) {
                last = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new LedgerUnavailableException("Interrupted while calling the ledger", e);
            }
            LOG.warn("Ledger call {} {} failed (attempt {}/{}): {}", request.method(), request.uri().getPath(),
                    attempt, config.maxAttempts(), last.toString());
            if (attempt < config.maxAttempts()) {
                sleep(backoff);
                backoff = backoff.multipliedBy(2);
            }
        }
        throw new LedgerUnavailableException("Ledger unavailable after " + config.maxAttempts() + " attempts", last);
    }

    private static JsonNode parse(String body) {
        try {
            JsonNode json = body == null || body.isBlank() ? null : MAPPER.readTree(body);
            return json == null ? MAPPER.createObjectNode() : json;
        } catch (IOException e) {
            return MAPPER.createObjectNode();
        }
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LedgerUnavailableException("Interrupted while waiting to retry the ledger", e);
        }
    }

    @Override
    public void close() {
        http.close();
    }

    private record Answer(int status, JsonNode json) {
    }

    /**
     * @param baseUrl ledger service root, for example {@code http://ledger:8080} (no trailing slash)
     */
    public record Config(String baseUrl, Duration timeout, int maxAttempts, Duration initialBackoff)
            implements Serializable {

        public Config {
            Objects.requireNonNull(baseUrl, "baseUrl");
            Objects.requireNonNull(timeout, "timeout");
            Objects.requireNonNull(initialBackoff, "initialBackoff");
            baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
            if (maxAttempts < 1) {
                throw new IllegalArgumentException("maxAttempts must be at least 1");
            }
        }

        public static Config of(String baseUrl) {
            return new Config(baseUrl, Duration.ofSeconds(10), 5, Duration.ofMillis(500));
        }
    }
}
