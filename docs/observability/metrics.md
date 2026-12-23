# T502 指标口径

使用服务原端口的 `/actuator/prometheus`。common-web 暴露 `health,info,prometheus`，并用 `spring.application.name` 设置 `application` 标签。服务自己的配置优先。Prometheus 每 5 秒抓取并每 5 秒评估规则。

## 仪表盘

完整面板表达式在 [Grafana 配置](../../tools/observability/grafana/dashboards/trustscf.json)，告警表达式在 [规则文件](../../tools/observability/prometheus/rules/trustscf.yml)。

| 面板 | 指标与 PromQL 口径 | 单位 |
|---|---|---|
| 请求吞吐 | `sum by (application) (rate(http_server_requests_seconds_count{uri!~"/actuator.*"}[1m]))` | 请求/秒 |
| 5xx 和 4xx | 在吞吐查询中分子加 `outcome="SERVER_ERROR"` 或 `outcome="CLIENT_ERROR"`，除以同应用全部请求速率。面板在有总速率的应用上把缺失的错误分子补 0 | 比例 |
| 请求 p99 | `histogram_quantile(0.99, sum by (application, le) (rate(http_server_requests_seconds_bucket{uri!~"/actuator.*"}[1m])))` | 秒 |
| Outbox 积压 | `trustscf_outbox_pending` 与 `trustscf_outbox_oldest_age_seconds`，按 `application`、`outbox` 查看 | 条、秒 |
| 失败消息 | `trustscf_outbox_failed`，按 `application`、`outbox`、`status` 查看（T615） | 条 |
| Kafka 消费积压 | `kafka_consumer_fetch_manager_records_lag_max{application="reconcile"}`。Boot 的消费者工厂自定义器挂接 Micrometer 监听器，活跃消费者按客户端导出最大分区滞后 | 条 |
| 数据库连接池 | `sum by (application,pool) (hikaricp_connections_active) / sum by (application,pool) (hikaricp_connections_max)`，另显示 `hikaricp_connections_pending` | 比例、等待线程 |
| 网关上游 | `sum by (provider,endpoint,outcome) (rate(llm_gateway_upstream_requests_total[1m]))`。上游错误率用所有非 `success` 的尝试速率除以同 `provider,endpoint` 的总速率。延迟 p99 按 `provider,endpoint,le` 聚合 `llm_gateway_upstream_latency_seconds_bucket` 的一分钟速率再求分位数。回退按 `from_provider,to_provider,reason` 对 `llm_gateway_fallbacks_total` 求一分钟 `increase`；熔断图读取 `llm_gateway_circuit_state` | 次/秒、比例、秒、次、状态值 |
| 网关计费写入 | `sum by (application) (llm_gateway_usage_spool_rows)`；`sum by (reason) (increase(llm_gateway_usage_dropped_total[5m]))` | 行 |
| Agent 审计核验 | `max by (application, problem) (trustscf_agent_audit_problem_runs)` | 条 |

HTTP 5xx 错误率阈值 1%，p99 阈值 2 秒，沿用 [T501](https://github.com/yitingzhiqi/trustscf/issues/78)。4xx 单独显示。直方图包含 100 ms、500 ms、1 s 和 2 s 的 SLO 桶。聚合服务实例时先对累计桶速率求和，再估算 p99。各实例的 p99 直接求平均会给出错误结果。

## Outbox

| `outbox` | 应用 | 表 |
|---|---|---|
| `scf-ledger` | scf-core | `ledger_outbox`，待投递的链上锚定或状态变更 |
| `scf-event` | scf-core | `event_outbox`，待投递的 Kafka 事件 |
| `ledger-chain` | ledger | `ledger_message`，待提交给链实现的消息 |

每个任务默认每 15 秒读取一次 `PENDING` 条数及最早创建时间，包括正在租约中或退避中的消息。无待投递消息时年龄为 0。配置项为 `trustscf.scf.outbox.gauge-refresh-interval` 和 `trustscf.ledger.outbox.gauge-refresh-interval`。Prometheus 抓取只读内存值。刷新失败时保留上一轮结果并记录 `event=outbox_gauge_refresh_failed`，定位时应结合日志判断数值新鲜度。

`trustscf_outbox_failed` 用同一个刷新周期统计已停止重试、等人处理的消息：`scf-ledger` 的 `FAILED`，`ledger-chain` 的 `FAILED` 与 `DEAD`。重放成功或丢弃后不再计数。`scf-event` 没有失败状态，会一直重试。处理步骤见 [失败消息处理](failed-messages.md)。

## 网关上游

固定 endpoint 值包括 `chat`、`embeddings`、`rerank`、`responses`。尝试计数使用以下值。计时直方图按 `provider,endpoint` 记录尝试耗时，含熔断短路。熔断状态从现有 registry 读取，`breaker` 标签使用现有熔断器名称，语义缓存自己的模型调用用带 `semantic-cache:` 前缀的独立熔断器（ADR-0049），0 表示关闭，1 表示打开，2 表示半开。

| `outcome` | 来源 |
|---|---|
| `success` | 成功的 HTTP 回复，或网关原样透传的 3xx |
| `http_4xx` | 上游 4xx，429 单独统计 |
| `http_429` | 上游限流 |
| `http_5xx` | 上游返回 5xx |
| `timeout` | 连接或读超时归入现有 `upstream_timeout` |
| `io_error` | 传输、响应读取或适配失败，包括 `upstream_body_too_large`、Responses 转换失败 |
| `circuit_open` | 已有熔断器拒绝发起请求 |

缺少提供方配置时，若路由切换到下一个提供方，只增加 `provider_unavailable` 回退计数。其他固定回退原因是 `upstream_429`、`upstream_5xx`、`upstream_timeout`、`upstream_io`、`upstream_arrears`（欠费，ADR-0047）和 `circuit_open`。启动时按配置推导并注册实际路由可达的提供方组合和这些原因，默认组合为 `qwen → deepseek`。

每次非 `success` 的上游尝试记录 `event=upstream_failure`。通过外部 `requestId` 关联 k6、失败日志和网关请求完成日志，再用完成日志的 `usageRecordId` 查询 `llm_usage_record.request_id`。后者是内部 UUID，只有构造了用量行才会出现在日志中。模型、调用方和请求 ID 仅用于日志，指标标签使用有界的提供方、端点和结果。

## 网关计费写入

MySQL 写不进去或内存队列满时，计费行先存到网关本地磁盘，恢复后补写（[ADR-0040](../adr/0040-usage-spool.md)）。

| 指标 | 含义 |
|---|---|
| `llm_gateway_usage_spool_rows` | 磁盘上还没写进 MySQL 的行数，正常为 0 |
| `llm_gateway_usage_spooled_total` | 转存到磁盘的累计行数 |
| `llm_gateway_usage_dropped_total` | 真正丢失的行数，按 `reason` 区分 |

| `reason` | 来源 |
|---|---|
| `spool_full` | 磁盘文件达到 `billing.spool.max-size` |
| `spool_failed` | 写本地文件失败，例如磁盘满 |
| `rejected` | MySQL 拒绝这一行的内容，例如模型名超过 128 个字符 |
| `unreadable` | 本地文件里的行读不回来，例如进程崩溃时只写了半行，或文件被删 |

每次丢弃都有 `event=usage_dropped` 日志。除 `unreadable` 外都带 `usageRecordId`，可在同一 ID 的请求完成日志里找到 token 和费用。

## Agent 审计核验

risk-agent 每小时把库里全部运行记录与链上哈希比对一次（[ADR-0042](../adr/0042-agent-audit-sweep.md)），处理步骤见 [Agent 审计核验](agent-audit.md)。

| 指标 | 含义 |
|---|---|
| `trustscf_agent_audit_problem_runs` | 最近一次核验发现的问题记录数，按 `problem` 区分：`TAMPERED`、`UNREADABLE`、`MISSING`、`UNANCHORED`。没查完的一次只会让数字变大，不会归零 |
| `trustscf_agent_audit_age_seconds` | 距上次完整核验的秒数；启动后还没完整核验过时，从启动算起 |

T502 演练栈为抓取这两项也启动 risk-agent，核验间隔缩短为 30 秒。

## 告警

| 告警 | 触发条件 | `for` |
|---|---|---|
| `TrustscfHighErrorRate` | 应用 HTTP 5xx 比例 > 1% | 1m |
| `TrustscfHighP99` | 应用 HTTP p99 > 2s | 2m |
| `LlmUpstreamErrorRate` | 同一 provider × endpoint 的非 success 比例 > 20% | 30s |
| `LlmCircuitOpen` | 熔断状态 = 1 | 0s |
| `OutboxBacklogAged` | 最老待投递消息 > 300s | 1m |
| `OutboxMessagesFailed` | 有等人处理的失败消息（> 0） | 1m |
| `KafkaConsumerLag` | reconcile 消费滞后 > 1000 条 | 2m |
| `DbPoolSaturated` | 应用连接池利用率 > 80% | 1m |
| `LlmUsageDropped` | 五分钟内有计费行丢失 | 0s |
| `LlmUsageSpoolBacklog` | 有计费行等待补写 | 2m |
| `AgentAuditProblem` | Agent 审计记录核验出问题（> 0） | 0s |
| `AgentAuditSweepStale` | 超过 3 小时没有完整核验 | 1m |

`for` 要求表达式持续成立，短于窗口的尖峰只进入 pending。通过 `/api/v1/alerts` 查看当前状态，演练通过 `ALERTS` 的样本确定进入 firing 的时间。
