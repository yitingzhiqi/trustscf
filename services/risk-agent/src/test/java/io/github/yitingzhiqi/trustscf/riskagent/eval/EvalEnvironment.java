package io.github.yitingzhiqi.trustscf.riskagent.eval;

import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.IotQueryApi;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.KnowledgeApi;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.LedgerApi;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.ReconcileApi;
import io.github.yitingzhiqi.trustscf.riskagent.scf.ScfCoreApi;
import io.github.yitingzhiqi.trustscf.riskagent.tool.IotTools;
import io.github.yitingzhiqi.trustscf.riskagent.tool.KnowledgeTools;
import io.github.yitingzhiqi.trustscf.riskagent.tool.LimitTools;
import io.github.yitingzhiqi.trustscf.riskagent.tool.ReconcileTools;
import io.github.yitingzhiqi.trustscf.riskagent.tool.ScfCoreTools;
import io.github.yitingzhiqi.trustscf.riskagent.tool.ToolRegistry;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

final class EvalEnvironment {

    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneOffset.UTC);

    private EvalEnvironment() {
    }

    static RiskAgentProperties agentProperties(Map<String, Object> overrides) throws IOException {
        var yaml = new YamlPropertySourceLoader().load("risk-agent", new ClassPathResource("application.yml"));
        var sources = new MutablePropertySources();
        sources.addLast(new MapPropertySource("overrides", overrides));
        yaml.forEach(sources::addLast);
        return new Binder(ConfigurationPropertySources.from(sources), new PropertySourcesPlaceholdersResolver(sources))
                .bind("trustscf.risk-agent", RiskAgentProperties.class).get();
    }

    static ToolRegistry tools(RiskAgentProperties properties, String localUrl) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        RestClient rest = RestClient.builder().baseUrl(localUrl).requestFactory(factory)
                .defaultHeader("X-Caller-Id", properties.scfCore().callerId())
                .defaultHeader("X-Caller-Roles", "RISK_AGENT")
                .build();
        HttpServiceProxyFactory proxies = HttpServiceProxyFactory.builderFor(RestClientAdapter.create(rest)).build();
        ScfCoreApi scf = proxies.createClient(ScfCoreApi.class);
        return new ToolRegistry(List.of(
                new LimitTools(),
                new ScfCoreTools(scf),
                new IotTools(proxies.createClient(IotQueryApi.class), proxies.createClient(LedgerApi.class),
                        properties),
                new KnowledgeTools(proxies.createClient(KnowledgeApi.class)),
                new ReconcileTools(proxies.createClient(ReconcileApi.class), scf, CLOCK)), properties.allowedTools());
    }
}
