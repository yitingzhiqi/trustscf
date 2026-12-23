# ADR-0023 LLM 网关对话路由、降级与熔断

- 状态：已决定
- 日期：2026-12-11
- 关联任务：[T402](../tasks/T402.md)
- 更新：[ADR-0047](0047-embedding-and-rerank-backup.md)（重排可降级到对话模型；欠费算降级原因；向量化的备用由 knowledge 负责）
- 依据：[Issue #64](https://github.com/yitingzhiqi/trustscf/issues/64)、[ADR-0022](0022-llm-gateway-skeleton.md)

## 路由与降级

网关根据 `X-Caller-Id` 和请求的 `provider/model` 按配置顺序匹配对话路由。第一条命中的规则可指定主目标和最多两个备用目标。厂商匹配不区分大小写，模型名和调用方精确匹配。没有匹配的规则时直接访问请求的模型。默认给千问对话配置 DeepSeek 备用，业务服务继续发原有的模型名。

向量空间和维度取决于具体模型，跨模型降级会让新向量与已入库向量不兼容。重排当前只有千问上游。两个端点各自有熔断器，仍访问请求的模型。R10 的对话单厂商风险得到缓解，向量化暂无替代，重排仍依赖千问（2026-12-23 起两者都有备用，见 ADR-0047）。

| 尝试结果 | 转下一个目标 | 熔断统计 |
|---|---|---|
| 2xx | 否 | 成功 |
| 429、5xx | 是 | 失败 |
| 连接或读取失败、超时 | 是 | 失败 |
| 熔断器拒绝尝试 | 是 | 不计 |
| 厂商缺 Key | 是 | 不计 |
| 4xx 且错误码为 `Arrearage`（欠费，ADR-0047） | 是 | 失败 |
| 其他 4xx | 否，透传 | 忽略 |
| 上游响应体超限 | 否，返回 502 | 忽略 |

候选耗尽时返回最后一次真实尝试的结果。上游状态、正文和 Content-Type 原样返回，只有 429 保留上游的 `Retry-After`。后续跳过的候选不覆盖真实结果。若实际尝试次数为零，优先返回 503 `provider_unavailable`，并标记最后一个缺 Key 的目标。若候选全部因熔断被跳过，则返回 503 `circuit_open`，标记最后一个候选，并用向上取整到秒的熔断等待时长作为 `Retry-After`。两种情况都返回 `X-Gateway-Attempts: 0`。请求校验失败时也返回该次数，并省略 `X-Gateway-Served-Model`。

`RestClient` 通过 JDK `HttpClient` 发送请求，保留上游 401 的响应体。原先的 `HttpURLConnection` 在流式发送请求体时会丢掉该正文。

## 熔断与超时

`read-timeout` 是每次尝试从发出请求到读完响应体的总时限（JDK HttpClient + Spring TimeoutHandler）；若上游已返回响应头、在响应体阶段超时，网关返回 502 `upstream_io` 而不是 504。

Resilience4j 的 `CircuitBreakerRegistry` 为每个厂商与端点组合维护一个本地熔断器，如 `qwen:chat`、`qwen:embeddings` 和 `qwen:reranks`。程序式调用把放行、外部请求、统计和忽略规则放在同一路径中，可直接核对 HTTP 结果与熔断记账。使用 BOM 管理的 `resilience4j-circuitbreaker`，无需 Spring Cloud 抽象、Spring Boot starter 或 AOP 注解。

默认按最近 20 次计入统计的调用计算失败率，至少积累 10 次才计算。失败率达到 50% 时从 CLOSED 切到 OPEN。等待 30 秒后，下次调用触发 HALF_OPEN，并允许 3 次探测，由探测失败率决定关闭或重新打开。慢调用不计为失败。每次状态转换记录含 `breaker`、`from`、`to` 的 WARN。

每个目标最多尝试一次，依次使用已配置的连接和读取超时。按每次都等到读取超时估算，最坏耗时约为目标数 × 读取超时，另需给连接、网关处理和网络留余量。调用方读取超时应覆盖该预算，例如允许三个目标、网关读取超时 120 秒时，调用方应在 360 秒之外再留连接及转发余量。若业务时限更短，应缩短网关每次尝试的超时以留出降级时间。调用方自行启用重试时，请另外计入多轮尝试的预算。

## 请求体改写

每次尝试从原始 JSON 构造请求，将 `model` 改成目标裸模型名。与原请求同厂商时只改模型名。跨厂商时，主目标和备用目标都删除 `enable_thinking`、`thinking`、`reasoning_effort`。OpenAI 将 `max_tokens` 改成 `max_completion_tokens`。其他厂商在只有 `max_completion_tokens` 时改回 `max_tokens`。千问设置 `enable_thinking: false`，DeepSeek 设置 `thinking: {"type":"disabled"}`，OpenAI 不补思考参数。

消息、工具定义、工具选择和其他参数保留。多轮工具调用可在回合之间换厂商，消息采用 OpenAI 兼容格式，工具执行仍由调用方负责。
