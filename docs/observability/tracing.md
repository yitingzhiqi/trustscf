# 调用链追踪（T614）

一次 Agent 请求跨三个服务，在 Jaeger 里是一条 trace。设计取舍见 [ADR-0038](../adr/0038-distributed-tracing.md)。

![千问在第二轮返回 503，llm-gateway 改用 DeepSeek 作答的调用链](images/trace-T614.png)

图里是一次出故障的请求，共 1.3 秒：

1. 蓝色是 gateway-edge：先查 Redis 限流，再转发。
2. 橙色是 risk-agent：第一轮模型调用后执行 `getReceivable`、`getOrder` 两个工具，再问第二轮。
3. 紫色是 llm-gateway：第一轮由千问回答；第二轮千问 169 ms 后返回 503（红色），随后 DeepSeek 用 411 ms 答完。

用户只看到请求成功。从图上能看出这次多花了 169 ms，原因是千问出错后切换。`getOrder` 的 258 ms 来自下游，不是 risk-agent 自己慢。

## 运行

在云端临时会话或获准的远程 Docker 主机执行，约 3 GB 内存。需要 JDK 25、Docker Compose、curl、jq、openssl。不需要模型 Key，模型和 scf-core 都是 WireMock 桩。

```sh
KEEP=1 make trace-demo   # 保留环境，在 http://127.0.0.1:55018 打开 Jaeger
make obs-down            # 清理
```

不带 `KEEP=1` 时跑完即删，结果留在 `tools/observability/results/<UTC>/`：`normal-trace.json`、`fallback-trace.json` 和接口返回。它与 `make obs-drill` 共用一套临时环境，不能同时跑。

脚本发两次请求，一次正常，一次让千问在第二轮返回 503，然后核对：每个请求只有一条 trace 和一个根；三个服务依次相接；伪造的 `traceparent` 没有生效；上游尝试的顺序和结果正确；trace 里没有问题原文、回答、业务单据、厂商报错、令牌和 actuator 请求。

## 从请求 ID 查到调用链

1. 取响应头 `X-Request-Id`，或错误响应体里的 `requestId`。
2. 在 gateway-edge 日志里找 `message` 为 `access` 且 `requestId` 相同的一行，读出 `traceId`。
3. 在 Jaeger 右上角按 trace id 查找。
4. 其他服务的日志也有 `traceId` 和 `spanId`，用同一个值就能搜全。

## 看哪些字段

| span | 含义 | 关键标签 |
|---|---|---|
| `http post /api/...` | 服务收到的请求 | `status`、`outcome`、`exception`（只有类名） |
| `chat <模型>` | Agent 的一轮模型调用 | `gen_ai.usage.input_tokens`、`gen_ai.usage.output_tokens`、`gen_ai.response.finish_reasons` |
| `execute_tool <工具>` | 一次工具执行 | `spring.ai.tool.definition.name` |
| `upstream <厂商>` | 网关对一家厂商的一次尝试 | `gen_ai.request.model`、`llm.gateway.endpoint`、`llm.gateway.outcome`（取值同 [指标口径](metrics.md)，未配置 Key 时为 `provider_unavailable`）、`http.response.status_code` |
| `evalsha`、`eval` | Redis 限流或额度脚本 | `db.operation` |

工具失败时错误文本会交给模型，`execute_tool` 本身不标红；看它下面的 HTTP span。

## 接入其他服务

加依赖 `common-tracing`；自己建的 `RestClient` 加 `.observationRegistry(...)`；部署时设置 `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT=http://<采集器>:4318/v1/traces`。只对内部服务这样做，调用外部厂商的客户端不要接。

## 实跑记录

2026-12-22，Claude Code 云端会话（JDK 25、4 核 16 GB），`KEEP=1 SKIP_BUILD=1` 用时 42 秒，全部核对通过。正常请求 23 个 span，故障请求 21 个。上图是这次的故障请求。耗时来自桩的固定延迟，只用来说明怎么读图，不是性能数据。
