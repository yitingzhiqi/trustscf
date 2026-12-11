package io.github.yitingzhiqi.trustscf.llmgateway;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@EnabledIfSystemProperty(named = "trustscf.ai.live", matches = "true")
@EnabledIfEnvironmentVariable(named = "TRUSTSCF_DASHSCOPE_API_KEY", matches = ".*\\S.*")
@EnabledIfEnvironmentVariable(named = "TRUSTSCF_DEEPSEEK_API_KEY", matches = ".*\\S.*")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LlmGatewayRoutingLiveIT {

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void unavailableQwen(DynamicPropertyRegistry properties) throws Exception {
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            String url = "http://127.0.0.1:" + socket.getLocalPort();
            properties.add("trustscf.llm-gateway.qwen.base-url", () -> url);
        }
    }

    @Test
    void fallsBackFromUnreachableQwenToLiveDeepSeek() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var response = http.send(LlmGatewayLiveIT.chatRequest(port), HttpResponse.BodyHandlers.ofString());
            LlmGatewayLiveIT.assertChat(response, "deepseek/deepseek-flash", "2");
        }
    }
}
