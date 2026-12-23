package io.github.yitingzhiqi.trustscf.mcp;

import java.net.http.HttpClient;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * One service, read as the caller. Only GET is offered, plus {@link #search} for the one read that knowledge
 * serves as POST; there is deliberately no general way to send anything else.
 */
class Downstream {

    private static final Logger log = LoggerFactory.getLogger(Downstream.class);
    private static final String REQUEST_ID_HEADER = "X-Request-Id";

    private final String name;
    private final RestClient client;

    Downstream(String name, McpProperties.Service service) {
        if (service.baseUrl() == null || service.baseUrl().isBlank()) {
            throw new IllegalStateException("trustscf.mcp." + name + ".base-url (TRUSTSCF_MCP_"
                    + name.replace('-', '_').toUpperCase(Locale.ROOT) + "_BASE_URL) is required");
        }
        this.name = name;
        var requests = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(service.connectTimeout()).build());
        requests.setReadTimeout(service.readTimeout());
        this.client = RestClient.builder().baseUrl(service.baseUrl()).requestFactory(requests).build();
    }

    /** @param subject what is asked for, e.g. {@code "应收 42"}, named in the error messages */
    <T> T get(Caller caller, String subject, ParameterizedTypeReference<T> type, String path, Object... variables) {
        return exchange(subject, () -> client.get().uri(path, variables).headers(h -> identify(h, caller))
                .retrieve().body(type));
    }

    <T> T search(Caller caller, String subject, ParameterizedTypeReference<T> type, Map<String, ?> query) {
        return exchange(subject, () -> client.post().uri("/api/knowledge/search").headers(h -> identify(h, caller))
                .contentType(MediaType.APPLICATION_JSON).body(query).retrieve().body(type));
    }

    private static void identify(HttpHeaders headers, Caller caller) {
        headers.set(Caller.ID_HEADER, caller.id());
        if (!caller.roles().isEmpty()) {
            headers.set(Caller.ROLES_HEADER, caller.roles());
        }
        String requestId = MDC.get("requestId");
        if (requestId != null) {
            headers.set(REQUEST_ID_HEADER, requestId);
        }
    }

    private <T> T exchange(String subject, Supplier<T> call) {
        T value;
        try {
            value = call.get();
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            log.info("{} answered {}", name, status);
            throw new ToolFailure(switch (status) {
                case 400 -> subject + "：参数格式不对";
                case 401, 403 -> "当前登录身份无权查看" + subject;
                case 404 -> "没有找到" + subject;
                default -> name + " 暂时不可用，请稍后再试";
            });
        } catch (RestClientException e) {
            log.warn("{} did not answer: {}", name, e.getClass().getSimpleName());
            throw new ToolFailure(name + " 暂时不可用，请稍后再试");
        }
        if (value == null) {
            throw new ToolFailure(name + " 暂时不可用，请稍后再试");
        }
        return value;
    }
}
