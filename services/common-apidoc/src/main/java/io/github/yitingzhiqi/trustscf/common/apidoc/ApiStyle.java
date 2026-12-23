package io.github.yitingzhiqi.trustscf.common.apidoc;

import static org.assertj.core.api.Assertions.assertThat;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import io.swagger.v3.oas.models.tags.Tag;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.util.StringUtils;

/** What all endpoints of a service have in common, so controllers only describe what is their own. */
public enum ApiStyle {

    /** Reached through gateway-edge with a bearer token; errors are RFC 9457 problems (common-web). */
    PUBLIC("http://localhost:8080", "gateway-edge", "bearerAuth", "Problem", "application/problem+json") {
        @Override
        SecurityScheme securityScheme() {
            return new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")
                    .description("JWT checked by gateway-edge. The roles claim (BUYER, SUPPLIER, FUNDER, RISK_AGENT) "
                            + "decides what the caller may do.");
        }

        @Override
        Schema<?> errorSchema() {
            var fieldError = new ObjectSchema().addProperty("field", new StringSchema())
                    .addProperty("message", new StringSchema());
            return new ObjectSchema().description("RFC 9457 problem. Branch on `code`, not on `detail`.")
                    .addProperty("type", new StringSchema().description("urn:trustscf:error: plus the code"))
                    .addProperty("title", new StringSchema().description("Name of the HTTP status"))
                    .addProperty("status", new IntegerSchema())
                    .addProperty("detail", new StringSchema())
                    .addProperty("instance", new StringSchema().description("Request path"))
                    .addProperty("code", new StringSchema().description("Stable, for example COMMON.FORBIDDEN"))
                    .addProperty("requestId", new StringSchema().description("Quote this when reporting a problem"))
                    .addProperty("errors", new ArraySchema().items(fieldError)
                            .description("Rejected fields, on validation errors only"));
        }
    },

    /**
     * The LLM gateway: service-to-service, caller id header, OpenAI-style error objects. Its {@code /api/**} paths go
     * through gateway-edge like any other service's (T621), so those are documented as {@link #PUBLIC}.
     */
    LLM_GATEWAY("http://llm-gateway:8080", "Inside the platform network only", "callerId", "GatewayError",
            "application/json") {
        @Override
        SecurityScheme securityScheme() {
            return new SecurityScheme().type(SecurityScheme.Type.APIKEY).in(SecurityScheme.In.HEADER)
                    .name("X-Caller-Id").description("Name of the calling service, `[A-Za-z0-9:._-]{1,64}`. Limits, "
                            + "cache and billing are kept per caller. Not a secret: the network is the boundary.");
        }

        @Override
        Schema<?> errorSchema() {
            return new ObjectSchema().description("Same shape as an OpenAI API error.")
                    .addProperty("error", new ObjectSchema().addProperty("message", new StringSchema())
                            .addProperty("type", new StringSchema().description("For example invalid_request_error"))
                            .addProperty("code", new StringSchema().description("For example invalid_model")));
        }
    };

    /** Set by gateway-edge from the token; whatever a client sends is replaced (ADR-0010). */
    private static final Set<String> GATEWAY_HEADERS = Set.of("X-Caller-Id", "X-Caller-Roles");
    private static final Set<String> ARTICLES = Set.of("a", "an", "the");
    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final String serverUrl;
    private final String serverDescription;
    private final String securityName;
    private final String errorName;
    private final String errorMediaType;

    ApiStyle(String serverUrl, String serverDescription, String securityName, String errorName,
            String errorMediaType) {
        this.serverUrl = serverUrl;
        this.serverDescription = serverDescription;
        this.securityName = securityName;
        this.errorName = errorName;
        this.errorMediaType = errorMediaType;
    }

    abstract SecurityScheme securityScheme();

    abstract Schema<?> errorSchema();

    OpenAPI document(String title, String description) {
        return new OpenAPI()
                .info(new Info().title(title).description(description).version("0.1.0"))
                .servers(List.of(new Server().url(serverUrl).description(serverDescription)))
                .security(List.of(new SecurityRequirement().addList(securityName)))
                .components(new Components().addSecuritySchemes(securityName, securityScheme()));
    }

    /** The style of one path; only {@link #LLM_GATEWAY} mixes two. */
    private ApiStyle of(String path) {
        return this == LLM_GATEWAY && path.startsWith("/api/") ? PUBLIC : this;
    }

    void complete(OpenAPI document) {
        document.getComponents().addSchemas(errorName, errorSchema());
        document.getPaths().keySet().stream().map(this::of).filter(style -> style != this).distinct().forEach(style ->
                document.getComponents().addSchemas(style.errorName, style.errorSchema())
                        .addSecuritySchemes(style.securityName, style.securityScheme()));
        if (document.getTags() != null) {
            document.setTags(document.getTags().stream().sorted(Comparator.comparing(Tag::getName)).toList());
        }
        var operationIds = new HashSet<String>();
        document.getPaths().forEach((path, item) -> item.readOperationsMap().forEach((method, operation) -> {
            String name = method + " " + path;
            ApiStyle style = of(path);
            style.complete(name, operation);
            if (style != this) {
                operation.setSecurity(List.of(new SecurityRequirement().addList(style.securityName)));
                operation.setServers(List.of(new Server().url(style.serverUrl).description(style.serverDescription)));
            }
            assertThat(operationIds.add(operation.getOperationId()))
                    .as("%s: another operation has the summary \"%s\"", name, operation.getSummary()).isTrue();
        }));
    }

    /** "Get an order" becomes getOrder: method names such as {@code get} repeat across controllers. */
    private static String operationId(String summary) {
        var words = Arrays.stream(summary.split("[^A-Za-z0-9]+")).filter(w -> !ARTICLES.contains(w)).toList();
        return StringUtils.uncapitalize(words.stream().map(StringUtils::capitalize).collect(Collectors.joining()));
    }

    private void complete(String name, Operation operation) {
        assertThat(operation.getSummary()).as("%s needs @Operation(summary = ...)", name).isNotBlank();
        operation.setOperationId(operationId(operation.getSummary()));
        if (operation.getParameters() != null) {
            operation.getParameters().removeIf(p -> "header".equals(p.getIn()) && GATEWAY_HEADERS.contains(p.getName()));
            operation.getParameters().stream().filter(p -> IDEMPOTENCY_KEY.equals(p.getName())).forEach(p -> p
                    .required(true)
                    .description("Chosen by the client, 1-128 visible ASCII characters. Repeating a request with the "
                            + "same key returns the first result instead of acting twice.")
                    .schema(new StringSchema().minLength(1).maxLength(128)));
        }
        // Sorted by status; any error the operation does not list is covered by `default`.
        var sorted = new ApiResponses();
        new TreeMap<>(operation.getResponses()).forEach((status, response) -> sorted.addApiResponse(status,
                status.startsWith("2") ? response : response.content(errorContent())));
        assertThat(sorted.keySet()).as("%s needs a success response", name).anyMatch(s -> s.startsWith("2"));
        sorted.addApiResponse("default", new ApiResponse().description("Any other error").content(errorContent()));
        operation.setResponses(sorted);
    }

    private Content errorContent() {
        return new Content().addMediaType(errorMediaType,
                new MediaType().schema(new Schema<>().$ref("#/components/schemas/" + errorName)));
    }
}
