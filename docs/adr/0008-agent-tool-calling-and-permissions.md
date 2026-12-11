# ADR-0008 Agent 工具调用与工具权限

- 状态：已决定
- 日期：2026-12-11
- 关联任务：T301（P3 后续 T302–T305 沿用）

## 背景

P3 的风控 Agent（risk-agent）要让模型调用工具：查应收、融资、批次温度、对账结果、制度文档，最后给出风控建议。要回答三件事：

1. 工具调用怎么实现。2026-12-11 用户已定：用 Spring AI 的工具调用（`@Tool`），再加一层日志，把每一步工具调用都记下来；可另写约 100 行手写循环做对照学习。
2. AGENTS.md 第 7 节和 ADR-0014 规定业务代码只经 `ModelClient` 调模型，不直接依赖 Spring AI 类型（P4 要换成 llm-gateway）。`@Tool` 本身就是 Spring AI 的注解，要说清楚边界。
3. 工具权限：哪些工具能给模型用，写操作（审批、放款）怎么防住。AGENTS.md 第 8 节：高风险操作不能让 Agent 绕过人工确认。

另一个前提：Spring AI 2.0 的 `ChatModel` 只负责把工具描述发给厂商、把模型的工具调用请求解析回来，不再自己执行工具（1.x 的“内部执行”没有了）。执行由调用方用 `ToolCallingManager` 完成，官方叫“用户控制的工具执行”。

## 备选方案

**工具循环放在哪、谁来驱动：**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：common-ai 里用 Spring AI 的 `ToolCallingManager` 执行工具，循环由 `ChatBackend` 自己驱动；`ModelClient.chatWithTools` 入参出参都是中立类型 | 协议转换（OpenAI 的 `tool_calls`/`tool` 消息、Anthropic 的 `tool_use`/`tool_result` 块）、JSON Schema 生成、参数转换都交给 Spring AI；我们控制最大轮数、每步计时和日志、工具报错的处理；业务代码看不到 `ChatModel`、`ToolCallback` | 要自己写约 60 行循环 |
| B：业务代码直接用 Spring AI `ChatClient` + `ToolCallAdvisor` | 代码最少 | 违反 ADR-0014；每步日志要靠 advisor 或 observation 拼，最大轮数、未提供工具的处理不在我们手里；要引入 `ChatClient` 相关自动配置（按 Boot 4.1 编译，R7） |
| C：完全手写（自己拼两家协议的 JSON） | 每一步都看得见 | 两套协议、Schema 生成都要自己维护；用户已选 Spring AI。只作为学习对照写在测试目录 |

**工具权限：**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：每个工具方法用 `@ToolAccess(READ_ONLY / WRITE)` 声明级别；配置里列白名单；启动时校验：未声明级别、白名单写错名字、白名单里有写工具，服务都起不来 | 配置错误不会悄悄放宽模型能做的事；级别和代码放在一起，评审一眼看到 | 新工具多写一个注解 |
| B：只靠白名单 | 简单 | 有人把写工具加进白名单就生效了，没有第二道闸 |
| C：只靠 scf-core 侧的角色授权（T112 的 `RISK_AGENT` 只读） | 已经有了 | 只管 scf-core，管不到别的服务；出错时已经发出了请求 |

## 决策

工具循环选 A，权限选 A，并保留 C 作为纵深防御。

- **接口**：`ModelClient.chatWithTools(ToolChatRequest)`。`ToolChatRequest` = 普通 `ChatRequest` + `AgentTools`（工具集）+ `maxTurns`（含最后回答在内的模型调用次数上限，1–20）。结果 `ToolChatResult` 含最终回答、结局（`ANSWERED` / `TURN_LIMIT`）、轮数、每一步 `ToolStep`（轮次、调用 id、工具名、参数原文、结果原文、是否失败、耗时）、累计 token、总耗时。
- **`@Tool` 的边界（对 ADR-0014 的窄口子）**：业务代码只允许用 `@Tool`、`@ToolParam` 两个注解声明工具（它们只是元数据）。把对象转成工具（`AgentTools.fromAnnotated`）、调用、协议都在 common-ai 里。P4 换 llm-gateway 时，工具仍在业务服务里执行，只是每轮的模型调用改走网关，业务代码不改。
- **循环**（`ChatBackend.callWithTools`）：调模型 → 没有工具调用就结束 → 有则先检查工具名都在本次提供的集合里（不在就整个运行失败，`INVALID_RESPONSE`，什么都不执行）→ `ToolCallingManager.executeToolCalls` 执行 → 把对话历史（含助手的工具调用和工具结果）带回去再调。到 `maxTurns` 还在要工具就停（`TURN_LIMIT`），最后一轮要的工具不执行。`ToolCallingManager` 关掉按名字回退查找（`resolutionFallbackEnabled=false`），只认本次传入的工具。
- **每步日志**（`ToolStepRecorder`）：每个工具包一层，计时、记录，并打一行日志：轮次、工具名、耗时、是否失败、参数和结果 SHA-256 的前 16 位、结果长度。不打参数和结果原文（可能含业务数据，AGENTS.md 第 7 节）；原文在 `ToolStep` 里返回给调用方，T304 落库审计。risk-agent 把运行 id 放进 MDC（`agentRunId`），同一次运行的模型和工具日志能一起查。
- **工具报错不终止运行**：工具抛异常时，模型拿到一段错误文本，可以换个办法。只有 `AgentToolException` 的消息会给模型看（由工具作者保证不含内部地址、凭据）；其他异常一律只给 `ERROR: tool failed (internal error)`，防止把数据库地址、堆栈细节送进提示词。
- **`returnDirect` 禁用**：Spring AI 允许工具结果不经模型直接当回答返回，会绕过最后一轮，`AgentTools` 遇到就拒绝。
- **工具顺序固定**：按名字排序后发给模型，每次运行看到的工具列表一致（便于复现和以后的提示词缓存）。
- **权限**（risk-agent `ToolRegistry`）：每个 `@Tool` 方法必须有 `@ToolAccess`；只提供 `trustscf.risk-agent.allowed-tools` 里列出的工具，名字写错启动失败；`WRITE` 级工具即使在白名单里也拒绝启动。T303 起，写操作只能由 Agent 给出建议，由人在 scf-core 现有接口上确认执行，不做成模型能直接调用的工具。
- **纵深防御**：risk-agent 调 scf-core 一律带 `X-Caller-Id: risk-agent`、`X-Caller-Roles: RISK_AGENT`（T112），即使代码里混进了写调用，scf-core 也会 403。
- **默认上限**：`max-turns` 6（T302 起 8）、每轮 `max-tokens` 1024，可配。

### T302 补充（2026-12-11）：只读工具接哪些服务

- 九个只读工具：scf-core 的 `getReceivable`、`getOrder`、`getGoodsReceipt`、`getFinancing`；IoT 的 `getBatchTemperature`、`verifyBatchAnchors`；reconcile 的 `getLatestReconciliation`、`arbitrateDiscrepancy`；knowledge 的 `askPolicy`。全部 `READ_ONLY`、全部在白名单。
- **IoT 数据经 iot-ingest 查询接口（用户 2026-12-11 选 B）**：ClickHouse 里的批次窗口表由 flink-jobs 只写不读。备选 A 是 risk-agent 直读（代码少，但成了第 7 节“不跨服务直连数据库”的例外）。用户选 B：iot-ingest 作为 IoT 领域的对外接口，新增 `GET /api/iot/batches/{batchId}/windows?limit=`，risk-agent 只调这个接口。iot-ingest 读 ClickHouse 时有三道限制：
  1. 独立只读账号 `iot_query_ro`，只有 `iot_batch_anchor` 一张表的 SELECT（`.env.example` 里有建账号语句）；
  2. 走 ClickHouse HTTP 接口的 GET，ClickHouse 对 GET 一律按只读执行；
  3. 批次号作为查询参数（`{batch:String}`）传，不拼进 SQL，且先按 `[A-Za-z0-9_-]{1,64}` 校验。
  该查询是可选功能：没配 `TRUSTSCF_IOT_QUERY_CLICKHOUSE_URL` 时 iot-ingest 照常接入，查询返回 503 `IOT.QUERY_UNAVAILABLE`。gateway-edge 不路由到它，只供服务间调用。
- **存证核验的范围**：`verifyBatchAnchors` 把 ClickHouse 里每个窗口的 Merkle Root 与 ledger 链上存证比对。它能发现时序库的汇总被改过，但不重算对象存储里的原始读数（那需要 S3 和 Merkle 树代码，在 flink-jobs 的 `make iot-batch-verify` 里）。工具结果的 `scope` 字段把这一点直接告诉模型，避免它说过头。单次最多核验 50 个窗口（每个窗口一次 ledger 请求），超温窗口优先。
- **给模型的是摘要**：温度工具在 Java 里汇总，一个批次几百个窗口只回几十个数；超温窗口、核验有问题的窗口、对账差异各最多列 20 条；知识库引用原文截到 200 字。工具描述本身约占每轮 5k 输入 token。
- **每个下游都带 `X-Caller-Id`**；base URL 缺一个服务就起不来。knowledge 自己要调模型，读超时 60 秒；iot-ingest 10 秒；其他 5 秒。
- `max-turns` 从 6 调到 8：一次融资评估典型是 4 轮（应收与融资 → 订单 → 温度、核验、对账、制度并发一轮 → 回答），留出模型查错 id 后重试的余量。

## 后果

- 好处：业务代码只写普通 Java 方法加注解；协议、Schema 由 Spring AI 维护；我们控制轮数、日志、报错和权限，测试能在本地假服务器上逐字节检查两家协议。
- 代价：common-ai 多了约 300 行；`@Tool` 注解让业务模块编译期依赖 `spring-ai-model`（经 common-ai 传递引入，不新增依赖）。
- 同一轮内多个工具调用按顺序执行，不并行。T302 工具多了以后如果延迟成问题再评估。
- 运行不落库（T304 做），所以 `POST /api/risk-agent/runs` 暂无幂等键：所有工具只读，重复请求只多花 token、不改状态。T304 落库时按请求 id 去重。
- 重新评估时机：P4 接 llm-gateway；需要流式输出；或需要以 MCP 对外暴露工具（架构文档提到 MCP，T301 不做）。

## 验证

- `ToolCallingTest`（common-ai）：千问协议下“工具 → 回答”两轮，检查发出的 `tools` 定义、第二轮带回的 `tool_calls` 与 `tool` 消息；Claude 协议下 `tool_use` / `tool_result`；两个工具同轮失败（内部异常不泄露、`AgentToolException` 消息透传）；轮数上限；模型要未提供的工具时什么都不执行；`returnDirect`、重名、无工具方法、白名单写错都在构造时拒绝。
- `ToolRegistryTest`、`ScfCoreToolsTest`、`RiskAgentApiTest`（risk-agent）：写工具进白名单、工具无级别都起不来；请求 scf-core 带调用方头；scf-core 404/403/5xx/不可达变成简短消息；模型不可用返回 503。
- `RiskAgentLiveIT`（真实千问，需 `-Dtrustscf.ai.live=true`）：2026-12-11 云端实测 qwen-plus 选对了工具和参数，2 轮、约 9.8 秒、约 1.1k 输入 token，回答引用了工具结果中的状态和金额。
- T302：`ScfCoreToolsTest`、`IotToolsTest`、`ReconcileToolsTest`、`KnowledgeToolsTest`、`DownstreamConfigurationTest`；iot-ingest 的 `BatchWindowControllerTest` 与 `BatchWindowRepositoryIT`（真实 ClickHouse，Testcontainers）验证查询参数化、`FINAL` 去重、恶意批次号只是值、只读账号读不到别的表也写不进；`RiskAgentLiveIT.modelChainsTheToolsForAFinancingReview` 真实千问串起 8 次工具调用。
- `HandRolledToolLoop`（测试目录）：约 100 行手写循环，对同一组假应答发出与 Spring AI 版相同的对话结构，作学习对照。
