# ADR-0038 分布式追踪：Micrometer Tracing + OpenTelemetry，用 Jaeger 查看

- 状态：已决定
- 日期：2026-12-22
- 关联任务：[T614](../tasks/T614.md)
- 取代：[ADR-0029](0029-observability-stack.md)「取舍」一节里不做分布式追踪的决定。该 ADR 的指标、告警和请求 ID 关联继续有效

## 背景

T502 时故障路径集中在网关和用量行，请求 ID 够用。加了风控 Agent 之后，一次融资评估会跨 gateway-edge、risk-agent、llm-gateway，中间有多轮模型调用和多次工具调用。risk-agent 调 llm-gateway 时不传请求 ID，网关会另生成一个，所以要靠时间去对日志，看不出慢在哪一轮、哪家模型。

## 备选方案

| 方案 | 优点 | 缺点 |
|---|---|---|
| 只把 `X-Request-Id` 一路传下去 | 改动最小，不加依赖 | 只能把日志归到一起，没有父子关系和耗时图 |
| OpenTelemetry Java Agent | 不改代码，自动覆盖很多库 | 启动参数和镜像都要改；与 Boot 已有的 Micrometer 观测重复；哪些内容会导出不容易控制 |
| Micrometer Tracing + OpenTelemetry（选用） | Boot 4 自带自动配置；HTTP、Redis、Spring AI 已经有观测点，接上就出 span | 自己用静态 `RestClient.builder()` 建的客户端要手工接 `ObservationRegistry` |

存储用 Jaeger 2（内存存储、一个容器、直接收 OTLP）。Tempo 能和现有 Grafana 合并，但要多配存储和数据源，一次性环境里用不上。服务只认 OTLP 地址，以后换 Tempo 不用改代码。

## 决策

1. 新模块 `services/common-tracing`，servlet 和 reactive 服务都能用，加一个依赖即接入。先接 gateway-edge、risk-agent、llm-gateway。不用 `spring-boot-starter-opentelemetry`，因为它还会带上 OTLP 指标推送，指标仍归 Prometheus。
2. 默认不导出。设置 `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT` 才发送；没设置时 trace id 仍进日志、仍往下游传。Jaeger 不可用只丢 span，不影响请求。
3. 采样率默认 1.0（Boot 默认 0.1），用 `MANAGEMENT_TRACING_SAMPLING_PROBABILITY` 调。流量小，漏掉一条比多存几条更麻烦。
4. 追踪从 gateway-edge 开始。客户端带来的 `traceparent`、`tracestate`、`baggage` 在观测开始前删除，外部不能混进已有的 trace，也不能替自己关掉采样。baggage 全局关闭。
5. 追踪到 llm-gateway 为止。发给模型厂商的请求不带 `traceparent`，ModelClient 直连厂商时也不带。
6. 日志的保密规则同样用在 span 上。导出前去掉异常消息和堆栈（只留异常类型）、去掉 URL 查询串；提示词、回答、工具参数和结果不进 span。
7. llm-gateway 每次尝试上游是一个 span，写明厂商、模型和结果，熔断短路也算一次。它直接用 `Tracer`，不用 `Observation`，因为 T502 的 `UpstreamMetrics` 已经计数和计时，再加会多出一套重复指标。
8. actuator 和探针请求在导出时过滤，HTTP 指标口径不变。

## 后果

- 排障路径变成：请求 ID → gateway-edge 访问日志里的 `traceId` → Jaeger。用法见 [tracing.md](../observability/tracing.md)。
- 新增依赖：`micrometer-tracing-bridge-otel`、`opentelemetry-exporter-otlp`、`spring-boot-micrometer-tracing-opentelemetry`，测试用 `micrometer-tracing-test`；版本都由 Boot 管理。
- risk-agent、knowledge 会多出 Spring AI 的 `gen_ai.client.operation` 和 `spring.ai.tool` 指标，risk-agent 另有 `http.client.requests`。现有面板和告警不受影响。
- scf-core、ledger、reconcile、knowledge、iot-ingest 还没接入，在图里只看得到 risk-agent 一侧的调用。Kafka 消息、outbox 和 Agent 存证的后台投递不在请求的 trace 里；Agent 存证的投递会另起一条 trace。
- 流量变大时，先降采样率，再考虑在采集端按错误和耗时做尾部采样。

## 验证

- 单元测试：`CommonTracingTest`、`RedactingSpanExporterTest`、`GatewayEdgeTest`、`ModelClientGatewayTest`、`TracePropagationTest`、`ProxyRoutingTest`。
- 端到端：`make trace-demo`，2026-12-22 在云端会话通过，记录见 [tracing.md](../observability/tracing.md)。
