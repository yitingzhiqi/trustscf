package io.github.yitingzhiqi.trustscf.mcp;

import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import java.util.List;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.ai.mcp.server.webmvc.transport.WebMvcStatelessServerTransport;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerExceptionResolver;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
class McpConfiguration {

    /** Replaces Spring AI's transport, which has no way to configure who the caller is. */
    @Bean
    WebMvcStatelessServerTransport webMvcStatelessServerTransport(
            @Qualifier("mcpServerJsonMapper") JsonMapper json, McpServerStreamableHttpProperties properties) {
        return WebMvcStatelessServerTransport.builder()
                .jsonMapper(new JacksonMcpJsonMapper(json))
                .messageEndpoint(properties.getMcpEndpoint())
                .contextExtractor(request -> {
                    var headers = request.headers().asHttpHeaders();
                    String roles = headers.getFirst(Caller.ROLES_HEADER);
                    return new Caller(headers.getFirst(Caller.ID_HEADER), roles == null ? "" : roles).toContext();
                })
                .build();
    }

    @Bean
    FilterRegistrationBean<CallerFilter> callerFilter(
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors,
            McpServerStreamableHttpProperties properties) {
        var registration = new FilterRegistrationBean<>(new CallerFilter(errors));
        registration.addUrlPatterns(properties.getMcpEndpoint());
        return registration;
    }

    @Bean
    List<SyncToolSpecification> toolSpecifications(McpProperties services) {
        return ToolCatalog.of(List.of(
                new TradeTools(new Downstream("scf-core", services.scfCore())),
                new BatchTools(new Downstream("iot-ingest", services.iotIngest())),
                new ReconcileTools(new Downstream("reconcile", services.reconcile())),
                new DocumentTools(new Downstream("knowledge", services.knowledge())),
                new LedgerTools(new Downstream("ledger", services.ledger()))));
    }
}
