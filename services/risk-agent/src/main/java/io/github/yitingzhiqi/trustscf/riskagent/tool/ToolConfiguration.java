package io.github.yitingzhiqi.trustscf.riskagent.tool;

import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ToolConfiguration {

    @Bean
    ToolRegistry toolRegistry(List<RiskTool> beans, RiskAgentProperties properties) {
        return new ToolRegistry(beans, properties.allowedTools());
    }
}
