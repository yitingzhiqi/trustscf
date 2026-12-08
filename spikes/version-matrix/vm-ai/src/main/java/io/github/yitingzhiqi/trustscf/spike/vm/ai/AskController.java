package io.github.yitingzhiqi.trustscf.spike.vm.ai;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Spike-only endpoint. Real services must go through the ModelClient abstraction
 * (AGENTS.md section 7), not a ChatClient wired straight into a controller.
 */
@RestController
class AskController {

    private final ChatClient chatClient;

    AskController(ChatClient.Builder builder) {
        this.chatClient = builder
                .defaultSystem("You are a supply chain finance assistant. Answer briefly.")
                .build();
    }

    @GetMapping("/api/ask")
    String ask(@RequestParam String q) {
        return chatClient.prompt().user(q).call().content();
    }
}
