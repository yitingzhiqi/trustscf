# ADR-0022 LLM 网关骨架

- 状态：已决定
- 日期：2026-12-11
- 关联任务：[T401](../tasks/T401.md)
- 依据：[Issue #60](https://github.com/yitingzhiqi/trustscf/issues/60)

## 决策

用户于 2026-12-11 选定普通 Spring MVC 服务。控制器读取 JSON 树并校验请求，`ProxyService` 通过 Spring `RestClient` 转发。T401 要在转发前改写请求体中的 `model`，MVC 服务能直接完成这一步，当前三个端点无需引入 Spring Cloud Gateway 或配置过滤器链。

调用方用 `<provider>/<模型名>` 指定上游，例如 `qwen/qwen-plus`。网关在第一个斜线处分隔，按不区分大小写的厂商名选择地址，把 `model` 写回裸模型名。其余 JSON 字段完整透传。使用 JSON 树可以保留各家的扩展字段与工具 Schema，无需为了每次厂商协议扩展修改网关 DTO。上游的状态码、正文与 `Content-Type` 透传，429 同时透传 `Retry-After`。

`ModelClient` 由 `trustscf.ai.gateway.enabled` 切换到网关。各厂商的请求参数仍由 `common-ai` 装配。工具每轮作为普通对话请求发给网关，业务服务按 ADR-0008 在本地执行工具。T401 只支持非流式请求，且没有 Anthropic Messages 适配，因此 `stream: true` 与 `claude/...` 当前返回 400。（T622 起对话支持 `stream: true`，见 [ADR-0046](0046-streaming-answers.md)。）

## 信任边界与后续挂点

网关只供内网调用。和 T112 的 scf-core 一样，它信任内网调用方提供的 `X-Caller-Id`，只验证格式，不用这个头做密码学认证。可信网络入口负责阻止未受信服务直接访问或冒充调用方。网关不把调用方标识及入站 `Authorization` 交给上游，仅用自身配置的厂商 Key 发起请求。每次请求记录一次结构化 INFO，含调用方、端点、厂商、模型、状态码、延迟和可读取的 token 数。

T401 的转发不写库、不计费，没有网关侧持久副作用，因此不要求幂等键。T406 增加计费落库时再处理重复请求与幂等。统一的转发服务留出上游调用前后的挂点，由 T402–T406 分别引入路由熔断、限流、缓存、脱敏和计费。
