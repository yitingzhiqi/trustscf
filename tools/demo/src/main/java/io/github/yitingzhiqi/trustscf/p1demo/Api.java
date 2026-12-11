package io.github.yitingzhiqi.trustscf.p1demo;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * JSON over the JDK HTTP client, the way the demos (P1 and P2) call every service. A reply whose status is not in the
 * expected set ends the demo with the service's error code, so a broken step is never printed as success.
 */
public final class Api {

    public static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Duration timeout;

    /** Every call may take up to 30 seconds. */
    public Api() {
        this(TIMEOUT);
    }

    /** @param timeout per request; the risk agent (P3) calls a model several times in one request */
    public Api(Duration timeout) {
        this.timeout = timeout;
    }

    /** One answer: status, the {@code Idempotent-Replayed} header and the parsed body (empty object if none). */
    public record Reply(int status, boolean replayed, JsonNode body) {
    }

    /**
     * The identity gateway-edge forwards after verifying a JWT ({@code X-Caller-Id}, {@code X-Caller-Roles},
     * ADR-0010). The demo calls services directly, so it sends what the gateway would.
     */
    public record Caller(String id, String roles) {
    }

    /**
     * POST a command.
     *
     * @param idempotencyKey sent as {@code Idempotency-Key}; null for APIs that dedupe on the body instead
     * @param bearer         operator credential for internal endpoints; null everywhere else. Never printed.
     */
    public Reply post(URI uri, String idempotencyKey, Object body, String bearer, Set<Integer> expected) {
        return post(null, uri, idempotencyKey, body, bearer, expected);
    }

    /** POST a command as {@code caller} (null: no identity headers). */
    public Reply post(Caller caller, URI uri, String idempotencyKey, Object body, String bearer,
            Set<Integer> expected) {
        var builder = HttpRequest.newBuilder(uri).timeout(timeout).header("Content-Type", "application/json")
                .POST(body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        identify(builder, caller);
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        if (bearer != null) {
            builder.header("Authorization", "Bearer " + bearer);
        }
        return send(builder.build(), expected);
    }

    public Reply get(URI uri, Set<Integer> expected) {
        return get(null, uri, expected);
    }

    public Reply get(Caller caller, URI uri, Set<Integer> expected) {
        var builder = HttpRequest.newBuilder(uri).timeout(timeout).GET();
        identify(builder, caller);
        return send(builder.build(), expected);
    }

    private static void identify(HttpRequest.Builder builder, Caller caller) {
        if (caller != null) {
            builder.header("X-Caller-Id", caller.id()).header("X-Caller-Roles", caller.roles());
        }
    }

    private Reply send(HttpRequest request, Set<Integer> expected) {
        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new DemoException("Cannot reach " + request.uri() + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DemoException("Interrupted while calling " + request.uri(), e);
        }
        JsonNode body = response.body() == null || response.body().isBlank()
                ? JSON.createObjectNode() : JSON.readTree(response.body());
        if (!expected.contains(response.statusCode())) {
            throw new DemoException(request.method() + " " + request.uri().getPath() + " answered HTTP "
                    + response.statusCode() + " " + body.path("code").asString("") + " "
                    + body.path("detail").asString(""));
        }
        boolean replayed = response.headers().firstValue("Idempotent-Replayed").map("true"::equalsIgnoreCase)
                .orElse(false);
        return new Reply(response.statusCode(), replayed, body);
    }

    /** A step failed; the message says which call and what the service answered. */
    public static final class DemoException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public DemoException(String message) {
            super(message);
        }

        public DemoException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
