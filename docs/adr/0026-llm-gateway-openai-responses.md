# ADR-0026 LLM 网关适配 OpenAI Responses API

- 状态：已决定
- 日期：2026-12-11
- 关联任务：[T407](../tasks/T407.md)
- 依据：[Issue #69](https://github.com/yitingzhiqi/trustscf/issues/69)、[ADR-0022](0022-llm-gateway-skeleton.md)、[ADR-0023](0023-llm-gateway-routing-and-circuit-breaker.md)

## 背景与决策

P3 的 Agent 评测缺少 OpenAI 候选数据（R19）。规划者用 `gpt-5.5` 在 `/v1/chat/completions` 同时发送函数工具与 `reasoning_effort=medium`，OpenAI 返回 400，报错原文见 Issue #69：

> Function tools with reasoning_effort are not supported for gpt-5.5 in /v1/chat/completions. To use function tools, use /v1/responses ...

`/v1/responses` 支持这两个参数组合。网关保留对外的 Chat Completions 契约。在每次实际尝试 OpenAI 对话时，先按既有路由规则改写目标，再由 `OpenAiResponsesAdapter` 转为 Responses 请求，最后把成功响应转回 Chat Completions。主目标与备用目标使用同一转换流程。由网关集中承担厂商协议变化，`common-ai` 与调用它的业务代码可以继续使用现有的 `ModelClient`。

## 历史重放与语义

每轮请求都携带调用方提供的历史，按顺序写入 `input`。历史工具调用带 `call_id`、`name`、`arguments`，省略 Responses 项的 `id`。工具结果用相同的 `call_id` 关联。工具函数缺省 `strict` 时写入 `false`，保留 Chat Completions 的语义。Responses 的默认严格处理可能让同一份 Schema 产生不同的验证结果。

适配器固定写入 `store:false`，每轮重新提交所需历史，网关无需保存会话，OpenAI 侧也不保存可供续接的响应。此模式无需 `previous_response_id`，也不会向客户端返回加密推理内容。返回的 `reasoning` 项会被丢弃。多轮工具调用时，模型下一轮可以看到工具调用和结果，无法看到上一轮的推理过程，效果可能略差，由评审者补跑 T306 的 OpenAI 候选时观察。

## 错误与回退

请求仅接受 Issue #69 第 3 节的字段。未映射的顶层字段，例如 `logprobs`、`top_logprobs`、`audio`、`modalities`、`prediction`、`seed`、`stop`、`frequency_penalty`、`presence_penalty`、`logit_bias`、`stream_options`、`functions`、`function_call`，以及 `n` 不等于 1、未知消息角色、非文本内容部件、非函数工具，都会在该次尝试返回 400 `unsupported_parameter`。错误消息只包含字段名，该尝试不访问上游，也不继续降级。现有流式拒绝规则继续生效。（T622 起流式请求整段取回后一次发出，`stream_options` 由网关处理，见 [ADR-0046](0046-streaming-answers.md)。）

上游非 2xx 仍透传原始错误，降级、熔断和响应体限制沿用 ADR-0023。上游 2xx 的正文若无法解析为 JSON 对象或 `status=failed`，返回 502 `upstream_invalid_response`，不降级。转换后的 `usage.total_tokens` 供现有 T403 配额逻辑读取。

生产默认以 `application.yml` 为准，`trustscf.llm-gateway.openai.chat-api` 默认为 `responses`。设置 `TRUSTSCF_LLM_GATEWAY_OPENAI_CHAT_API=chat-completions` 可回退到原转发路径和形状。非法值在启动时失败。旧 Java 构造入口的默认值 `chat-completions` 仅用于兼容现有测试夹具。

[OpenAI Responses API 参考](https://platform.openai.com/docs/api-reference/responses) · [迁移到 Responses API](https://platform.openai.com/docs/guides/migrate-to-responses)
