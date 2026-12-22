# common-ai

业务代码调模型的唯一入口 `ModelClient`（AGENTS.md 第 7 节，ADR-0014）。加依赖后注入即可：

```java
ChatResult answer = modelClient.chat(ChatRequest.of("你是供应链金融助手。", question).withMaxTokens(512));
EmbeddingResult vectors = modelClient.embed(new EmbeddingRequest(chunks, 1024));
RerankResult ranked = modelClient.rerank(new RerankRequest(question, candidates, 5)); // 最相关的在前

// 工具调用（ADR-0008）：工具是带 @Tool 注解的普通方法，循环、逐步日志、报错处理都在本模块
ToolChatResult run = modelClient.chatWithTools(new ToolChatRequest(
        ChatRequest.of(systemPrompt, question), AgentTools.fromAnnotated(myTools).only("getReceivable"), 6));
run.text(); run.outcome(); run.steps(); // ANSWERED / TURN_LIMIT；每一步的工具、参数、结果、耗时
```

工具抛 `AgentToolException` 时模型看到它的消息，抛其他异常时只看到 `internal error`；每一步打一行日志（工具名、耗时、成败、参数与结果的 SHA-256 前缀），不打原文。

| 配置 | 默认 | 说明 |
|---|---|---|
| `TRUSTSCF_DASHSCOPE_API_KEY` | 空 | 百炼 Key（北京地域）；空则千问对话、向量化和重排都不可用 |
| `TRUSTSCF_ANTHROPIC_API_KEY` | 空 | Claude Key；空则 Claude 不可用 |
| `TRUSTSCF_OPENAI_API_KEY` | 空 | OpenAI Key，供 T207 裁判与 T306 Agent 评测使用，空则不可用 |
| `TRUSTSCF_DEEPSEEK_API_KEY` | 空 | DeepSeek Key，供 T306 Agent 对比使用，空则不可用 |
| `trustscf.ai.default-chat-provider` | `QWEN` | 请求未指定厂商时用哪家 |
| `trustscf.ai.timeout` / `max-retries` / `max-tokens` | 60s / 2 / 1024 | |
| `trustscf.ai.qwen.chat-model` / `embedding-model` / `embedding-dimensions` | `qwen-plus` / `text-embedding-v4` / 1024 | |
| `trustscf.ai.qwen.rerank-model` / `rerank-base-url` / `rerank-timeout` | `qwen3-rerank` / `https://dashscope.aliyuncs.com/compatible-api/v1` / 10s | 重排（ADR-0007）：JDK HttpClient 直连，不重试，调用方失败时自己退回 |
| `trustscf.ai.claude.chat-model` | `claude-haiku-5-5` | |
| `trustscf.ai.openai.chat-model` / `reasoning-effort` / `base-url` | `gpt-5.5` / `medium` / `https://api.openai.com/v1` | 推理模型：发 `max_completion_tokens`（含推理 token），开着推理时不发温度 |
| `trustscf.ai.deepseek.chat-model` / `base-url` | `deepseek-flash` / `https://api.deepseek.com` | OpenAI 兼容对话和工具调用。每个请求显式关闭思考，现有工具循环不回传 `reasoning_content` |

请求可带温度和种子（`withTemperature`、`withSeed`）。厂商不接受的会自动去掉：种子只发给千问；Claude 和开着推理的 OpenAI 不发温度（ADR-0035）。

Key 只放 `.env` 或环境变量，不写进 YAML、Nacos 或提交。缺 Key 服务照常启动，调用时抛 `ModelClientException`（`kind=NOT_CONFIGURED`）。

测试：`make verify` 跑单测（本地假服务器，不花钱，也不受环境里真实 Key 的影响）。真实调用要显式打开：`./mvnw -pl services/common-ai verify -Dit.test=ModelClientLiveIT -Dtrustscf.ai.live=true`，只测设了 Key 的厂商，打印延迟。
DeepSeek 的真实工具调用由 `./mvnw -B -pl services/common-ai -am verify -Dit.test=DeepSeekLiveIT -Dfailsafe.failIfNoSpecifiedTests=false -Dtrustscf.ai.live=true` 验证。
