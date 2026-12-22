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

### T303 补充（2026-12-11）：风控建议与人工确认

- **谁去调 scf-core（用户 2026-12-11 选 A）**：备选 B 是 Agent 只出建议、资金方自己拿令牌调 scf-core，risk-agent 永远不写；代码最少，但确认与建议之间没有程序上的关联，确认时也不知道数据是否已变。用户选 A：建议存为“待确认动作”，资金方在 risk-agent 上确认，risk-agent 复核后以确认人身份调 scf-core 的审批或拒绝接口。
- **模型仍然拿不到写工具**：确认走独立的 HTTP 接口（`POST /api/risk-agent/proposals/{id}/decision`），只有人能调；`ScfDecisionClient` 不是工具，工具类也不能依赖它（`ToolIsolationTest`）。白名单里列写工具照旧启动失败。
- **身份**：评估、查看、确认三个接口只认 `FUNDER`；网关从本任务起路由 `/api/risk-agent/**`，所以 T301 的 `/runs`、`/tools` 也改为只认 `FUNDER`（Codex 评审指出：Agent 以 `RISK_AGENT` 身份能读所有当事方的单据，买方经它提问就绕过了 scf-core 的读权限）（网关写入的 `X-Caller-Roles`）。复核读取用 risk-agent 自己的 `RISK_AGENT` 只读身份；执行时转发确认人的 `X-Caller-Id` 与 `X-Caller-Roles`，由 scf-core 按 T112 的规则授权，risk-agent 不会以自己的名义写。风险：risk-agent 成了可以替人转发身份的服务，和其他内部服务一样依赖“只有网关能进来”的前提（ADR-0010），记入风险。
- **建议格式与防编造**：评估时在固定系统提示词后追加一段任务说明，要求最后只输出一个 JSON（结论、风险等级、摘要、理由、依据）。`AdviceParser` 逐条核对依据：本次运行里该工具有成功结果，且结果里同时有字段名和值（数字按数值比较，英文和数字按整词匹配）才算 `verified`。建议批准或拒绝而没有依据或有未核实依据的，降为 `MANUAL_REVIEW` 并写明原因；读不出 JSON、超长、到轮数上限也降级。核对证明“值确实来自这个工具”，不证明推理正确。
- **建议绑定数据快照**：存下评估时融资的状态、金额、更新时间。确认时重读，任何一项变了就是 `STALE`，必须重新评估；建议 30 分钟（可配）后过期。这样人确认的永远是“针对当前数据的建议”。
- **人可以不采纳**：决定与建议不同，或建议本身是 `MANUAL_REVIEW` 时，必须写理由，记为覆盖（`overridesAdvice`）。
- **并发与幂等**：状态 `PENDING → DECIDING → CONFIRMED` 都是带当前状态的条件更新，两个资金方同时确认只有一个抢到，另一个 409。调用方 id 与幂等键两列用 `utf8mb4_bin`，大小写不同即不同键。快照不符只能把 `PENDING` 改为 `STALE`，不会夺走别人正在执行（`DECIDING`）的决定。调 scf-core 的 `Idempotency-Key` 固定为 `risk-proposal-<id>`：scf-core 超时或 5xx 时停在 `DECIDING`，同一人同一决定重试会被 scf-core 当作重放，不会审批两次；重试时不再做快照比对（那时融资可能已经是 APPROVED）。scf-core 403 退回 `PENDING`，409 记为 `STALE`。评估接口按（调用方，`Idempotency-Key`）唯一，重复请求返回同一条建议、不再调模型；两个首次请求同时到达时可能都跑一次模型，后插入的输给唯一键，返回前者。
- **存储提前到 T303**：risk-agent 从本任务起有自己的库 `trustscf_risk_agent`（表 `ra_proposal`），T304 的审计表加在同一个库。
- 只覆盖审批与拒绝；放款仍是 scf-core 的“准备 + 运营内网确认”两步，不经 Agent。

## 后果

- 好处：业务代码只写普通 Java 方法加注解；协议、Schema 由 Spring AI 维护；我们控制轮数、日志、报错和权限，测试能在本地假服务器上逐字节检查两家协议。
- 代价：common-ai 多了约 300 行；`@Tool` 注解让业务模块编译期依赖 `spring-ai-model`（经 common-ai 传递引入，不新增依赖）。
- 同一轮内多个工具调用按顺序执行，不并行。T302 工具多了以后如果延迟成问题再评估。
- `POST /api/risk-agent/runs` 的运行不落库（T304 做），暂无幂等键：所有工具只读，重复请求只多花 token、不改状态。T304 落库时按请求 id 去重。
- 重新评估时机：P4 接 llm-gateway；需要流式输出；或需要以 MCP 对外暴露工具（架构文档提到 MCP，T301 不做）。

## 验证

- `ToolCallingTest`（common-ai）：千问协议下“工具 → 回答”两轮，检查发出的 `tools` 定义、第二轮带回的 `tool_calls` 与 `tool` 消息；Claude 协议下 `tool_use` / `tool_result`；两个工具同轮失败（内部异常不泄露、`AgentToolException` 消息透传）；轮数上限；模型要未提供的工具时什么都不执行；`returnDirect`、重名、无工具方法、白名单写错都在构造时拒绝。
- `ToolRegistryTest`、`ScfCoreToolsTest`、`RiskAgentApiTest`（risk-agent）：写工具进白名单、工具无级别都起不来；请求 scf-core 带调用方头；scf-core 404/403/5xx/不可达变成简短消息；模型不可用返回 503。
- `RiskAgentLiveIT`（真实千问，需 `-Dtrustscf.ai.live=true`）：2026-12-11 云端实测 qwen-plus 选对了工具和参数，2 轮、约 9.8 秒、约 1.1k 输入 token，回答引用了工具结果中的状态和金额。
- T302：`ScfCoreToolsTest`、`IotToolsTest`、`ReconcileToolsTest`、`KnowledgeToolsTest`、`DownstreamConfigurationTest`；iot-ingest 的 `BatchWindowControllerTest` 与 `BatchWindowRepositoryIT`（真实 ClickHouse，Testcontainers）验证查询参数化、`FINAL` 去重、恶意批次号只是值、只读账号读不到别的表也写不进；`RiskAgentLiveIT.modelChainsTheToolsForAFinancingReview` 真实千问串起 8 次工具调用。
- T303：`AdviceParserTest`（依据核对、降级、整词匹配）、`FinancingReviewApiTest`（评估幂等、只认 FUNDER、确认转发身份与幂等键、覆盖需理由、快照变化即 STALE、过期、scf-core 503 后同人同决定重试、403 退回、409 记 STALE）、`ToolIsolationTest`、`FinancingReviewIT`（真实 MySQL：快照往返、三人并发确认只发一次）、`FinancingReviewLiveIT`（真实千问 2026-12-11：第一次把整个超温窗口数组当依据值，整条回答读不出；已改为数组或对象值只记为未核实，并在说明里要求只写单个值，之后能读出：建议 MANUAL_REVIEW（制度要求超温须风控复核），8 条依据 7 条核实，模型仍有 1 条用数组作值、记为未核实）。
- `HandRolledToolLoop`（测试目录）：约 100 行手写循环，对同一组假应答发出与 Spring AI 版相同的对话结构，作学习对照。

### T304 补充（2026-12-11）：运行审计、存证与问答幂等

- 问答和融资评估共用 `ra_agent_run`、`ra_tool_call`。先提交 `RUNNING` 行，再调模型。成功时在一个事务内提交 `COMPLETED`、按调用顺序的工具步骤、摘要哈希和 `PENDING` 存证状态。模型异常记 `FAILED` 和失败类型，返回 503，工具步骤和存证均为空。
- 问答的幂等范围是资金方 id 和区分大小写的 `Idempotency-Key`。问题相同且已完成时从库重放，问题不同返回 409。仍在有效租约内的运行返回 409，租约已过或模型失败可用条件更新沿用原 `runId`，执行次数加一。融资评估继续使用提案自己的幂等键。
- 首次 POST、重放 POST 和 GET 均返回落库的工具参数（前 4000 字符），`argumentsTruncated` 标记截断。全文参数哈希进入摘要并保留在库里。工具结果只保留哈希和长度。重放返回库中当前的 `anchorStatus`，其余内容与首次一致。
- 运行摘要使用版本 1 的固定字段顺序、紧凑 UTF-8 JSON、精确到毫秒的 UTC 时间和小写 SHA-256。后台线程按租约认领到期行，通过 ledger 以 `agent-run:<runId>` 为业务键提交摘要哈希。2xx（含同键同哈希的重复提交）记 `SUBMITTED`，4xx 记 `REJECTED`，暂时故障按 5 秒至 5 分钟指数退避。运行接口在数据库提交后返回，ledger 交由后台处理。
- 资金方只能读取及核验自己的运行。核验从问题和回答重新算哈希，与存下来的工具哈希一起重建摘要，再将摘要交由 ledger 核验。`intact` 要求重算摘要等于库里的摘要且链上为 `MATCH`。详见 [T304](../tasks/T304.md)。
- T612 增加第十个只读工具 `compareWithLimit`（纯计算，不访问外部服务），并由代码核对问答来源与硬性规则，见 [ADR-0036](0036-code-decided-agent-checks.md)。
