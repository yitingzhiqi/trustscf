package io.github.yitingzhiqi.trustscf.llmgateway;

import java.net.SocketTimeoutException;
import java.net.URI;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

@Service
final class ProxyService {

    private final GatewayProperties properties;
    private final RestClient client;
    private final int responseLimit;

    ProxyService(GatewayProperties properties) {
        this.properties = properties;
        long maxResponseBytes = properties.maxResponseBody().toBytes();
        if (maxResponseBytes < 1 || maxResponseBytes >= Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "trustscf.llm-gateway.max-response-body must be between 1 and 2147483646 bytes");
        }
        this.responseLimit = (int) maxResponseBytes;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.connectTimeout());
        factory.setReadTimeout(properties.readTimeout());
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    Reply forward(String provider, String endpoint, byte[] body) {
        GatewayProperties.Provider upstream = switch (provider) {
            case "qwen" -> properties.qwen();
            case "deepseek" -> properties.deepseek();
            case "openai" -> properties.openai();
            default -> throw new IllegalArgumentException("Unsupported provider");
        };
        if (!StringUtils.hasText(upstream.apiKey())) {
            throw new GatewayError(503, "server_error", "provider_unavailable", "Provider key is not configured");
        }

        String baseUrl = endpoint.equals("/reranks") ? upstream.rerankBaseUrl() : upstream.baseUrl();
        URI uri = UriComponentsBuilder.fromUriString(baseUrl).pathSegment(endpoint.substring(1).split("/"))
                .build(true).toUri();
        try {
            return client.post().uri(uri)
                    .contentType(MediaType.APPLICATION_JSON)
                    .headers(headers -> headers.setBearerAuth(upstream.apiKey()))
                    .body(body)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        // Close the stream here so the request factory does not drain an oversized body.
                        try (var upstreamBody = response.getBody()) {
                            byte[] responseBody = upstreamBody.readNBytes(responseLimit + 1);
                            if (responseBody.length > responseLimit) {
                                throw new GatewayError(502, "server_error", "upstream_body_too_large",
                                        "Upstream response body exceeds the limit");
                            }
                            return new Reply(status, response.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE),
                                    status == 429 ? response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER) : null,
                                    responseBody);
                        }
                    });
        } catch (ResourceAccessException error) {
            if (error.getCause() instanceof SocketTimeoutException) {
                throw new GatewayError(504, "server_error", "upstream_timeout", "Upstream timed out");
            }
            throw new GatewayError(502, "server_error", "upstream_io", "Upstream connection or read failed");
        }
    }

    record Reply(int status, String contentType, String retryAfter, byte[] body) {
    }
}
