# risk-agent

融资风控 Agent（P3）。资金方问一句话，模型自己决定调哪些只读工具，拿到数据后作答（T301，ADR-0008）。

```bash
curl -s localhost:8080/api/risk-agent/runs -H 'Content-Type: application/json' \
  -H 'X-Caller-Id: FUNDER:bank-1' -H 'X-Caller-Roles: FUNDER' -H 'Idempotency-Key: question-1' \
  -d '{"question":"应收 712345678901234567 能融资吗？"}'
curl -s localhost:8080/api/risk-agent/tools -H 'X-Caller-Id: FUNDER:bank-1' -H 'X-Caller-Roles: FUNDER'   # 模型能用哪些工具、各自的级别
```

问答和工具列表都只认 `FUNDER`（T303 起）：Agent 以 `RISK_AGENT` 身份能读所有当事方的单据，买方、供应商若能直接问它，就绕过了 scf-core 的读权限。

## 运行审计与核验（T304）

`POST /api/risk-agent/runs` 需要 `Idempotency-Key`（1 至 128 个可见 ASCII 字符，区分大小写）。同一资金方用同一键问相同问题时，已完成的运行从库返回，`anchorStatus` 反映当前存证进度，其余内容与首次一致。换问题返回 409 `RISK_AGENT.IDEMPOTENCY_KEY_REUSED`。租约内的进行中请求返回 409 `RISK_AGENT.RUN_IN_PROGRESS`，已失败或租约到期后可用原键重试，沿用 `runId`。

```bash
curl -s "localhost:8080/api/risk-agent/runs/$run_id" \
  -H 'X-Caller-Id: FUNDER:bank-1' -H 'X-Caller-Roles: FUNDER'
curl -s "localhost:8080/api/risk-agent/runs/$run_id/verification" \
  -H 'X-Caller-Id: FUNDER:bank-1' -H 'X-Caller-Roles: FUNDER'
```

- 运行详情只开放给发起的资金方，含融资评估的运行。详情状态为 `RUNNING`、`COMPLETED` 或 `FAILED`。每次工具调用显示轮次、工具名、落库的前 4000 字符参数、`argumentsTruncated`、是否失败、结果的 SHA-256、长度和耗时。需要查看结果原文时向数据所属服务查询。
- 完成的运行有 `summarySha256`。后台从 `PENDING` 异步向 ledger 提交摘要哈希，受理后为 `SUBMITTED`，永久拒绝为 `REJECTED`。
- 核验为 `MATCH`、`MISMATCH` 或 `NOT_ANCHORED`。只有重算摘要等于库里的摘要且链上为 `MATCH` 时，`intact` 才为 `true`。未截断的工具参数也会重新计算哈希。未完成的运行返回 409 `RISK_AGENT.RUN_NOT_COMPLETED`，ledger 不可用返回 503 `RISK_AGENT.LEDGER_UNAVAILABLE`。

### 定时批量核验（T618）

每个实例每小时把库里全部运行与链上比对一次，结果写入 `ra_audit_report`、`ra_audit_finding`，并输出指标和日志。有问题时触发告警 `AgentAuditProblem`。带 `OPERATOR` 角色可查报告：`GET /api/risk-agent/ops/audit-reports` 与 `/{id}`。问题含义和处理步骤见 [Agent 审计核验](../../docs/observability/agent-audit.md)，设计理由见 [ADR-0042](../../docs/adr/0042-agent-audit-sweep.md)。

| 配置 | 默认 | 说明 |
|---|---|---|
| `TRUSTSCF_RISK_AGENT_SCF_CORE_BASE_URL` | 空（必填） | 例如 `http://scf-core:8080` |
| `trustscf.risk-agent.scf-core.caller-id` | `risk-agent` | 发给 scf-core 的 `X-Caller-Id`；角色固定 `RISK_AGENT`（只读，T112） |
| `TRUSTSCF_RISK_AGENT_RECONCILE_BASE_URL` / `_LEDGER_BASE_URL` / `_KNOWLEDGE_BASE_URL` | 空（必填） | 对账、链上核验、制度问答；都带 `X-Caller-Id`，knowledge 读超时 60s |
| `TRUSTSCF_RISK_AGENT_IOT_INGEST_BASE_URL` | 空（必填） | iot-ingest，批次温度窗口查询；Agent 不直连 ClickHouse |
| `trustscf.risk-agent.iot.max-windows` / `max-verified-windows` | 2016 / 50 | 一个批次最多读多少个 10 分钟窗口；一次核验最多比对多少个窗口 |
| `TRUSTSCF_RISK_AGENT_PROVIDER` | 空 = `trustscf.ai.default-chat-provider`（千问） | `QWEN` / `CLAUDE` / `OPENAI` / `DEEPSEEK` |
| `TRUSTSCF_RISK_AGENT_TEMPERATURE` / `_SEED` | 0 / 20261222 | 每次模型调用的温度与种子，空 = 厂商默认；厂商不接受的不会发出（ADR-0035） |
| `trustscf.risk-agent.max-turns` / `max-tokens` | 8 / 1024 | 每次运行最多调模型几次（含最后回答；问答被纠正重答时另计）；每次的输出上限 |
| `trustscf.risk-agent.allowed-tools` | 下表十个 | 白名单。写错名字或列入写工具，服务启动失败 |
| `TRUSTSCF_DASHSCOPE_API_KEY` 等 | | 见 `services/common-ai/README.md` |
| `SPRING_DATASOURCE_URL` / `_USERNAME` / `_PASSWORD` | 空（必填） | 库 `trustscf_risk_agent`、账号 `trustscf_risk_agent`（T303），Flyway 建表 |
| `trustscf.risk-agent.review.proposal-ttl` | 30m | 建议多久内可确认；过期须重新评估 |
| `trustscf.risk-agent.audit.run-lease` / `anchor-interval` | 5m / 5s | 问答运行租约和独立上链线程的轮询间隔 |
| `TRUSTSCF_RISK_AGENT_AUDIT_SWEEP_INTERVAL` / `_INITIAL_DELAY` | 1h / 1m | 两次批量核验的间隔、启动后多久做第一次。告警按 3 小时没有完整核验触发，间隔调大时要一起改规则 |
| `trustscf.risk-agent.audit-sweep.anchor-grace` | 15m | 完成多久后仍没上链才算问题 |

### 拦截编造的回答（T612）

问答的回答把没有成功调用过的工具当来源，或一次都没查到数据却写出新的数字时，不会直接返回。系统把固定的纠正文字发回模型重答一次，仍不合格就返回「已被系统拦截」的说明。日志里有 `risk agent answer not grounded` 或 `risk agent answer withheld`，只含工具名和回答哈希。两次尝试记在同一条运行里。

## 融资评估与人工确认（T303）

Agent 只给建议，审批与拒绝只能由资金方（`FUNDER`）确认后执行（ADR-0008 T303 补充）。三个接口都只认 `FUNDER`，身份来自网关写入的 `X-Caller-Id`、`X-Caller-Roles`：

```bash
# 1. 评估一笔待审批（REQUESTED）的融资，得到 PENDING 建议；同一 Idempotency-Key 重复请求返回同一条，不再调模型
curl -s localhost:8080/api/risk-agent/financing-reviews -H 'Content-Type: application/json' \
  -H 'X-Caller-Id: FUNDER:bank-1' -H 'X-Caller-Roles: FUNDER' -H 'Idempotency-Key: rv-1' \
  -d '{"receivableId":"42","financingId":"7"}'
# 2. 查看
curl -s localhost:8080/api/risk-agent/proposals/1 -H 'X-Caller-Id: FUNDER:bank-1' -H 'X-Caller-Roles: FUNDER'
# 3. 确认：APPROVE 或 REJECT；与建议不同（或建议是 MANUAL_REVIEW）时必须写 reason
curl -s localhost:8080/api/risk-agent/proposals/1/decision -H 'Content-Type: application/json' \
  -H 'X-Caller-Id: FUNDER:bank-1' -H 'X-Caller-Roles: FUNDER' -d '{"decision":"APPROVE"}'
```

- 建议是 JSON：`recommendation`（APPROVE / REJECT / MANUAL_REVIEW）、`riskLevel`、`summary`、`reasons`、`evidence`（工具、字段、值、`verified`）。依据要能在本次运行里该工具的成功结果中找到字段名和值才算 `verified`，文字引用忽略换行、空白等排版差异（ADR-0036）；建议批准或拒绝却没有依据、或有任何一条未核实的，改成 `MANUAL_REVIEW` 并写明 `downgrade`。
- 模型给出建议后，代码再按硬性规则核对（ADR-0036）：融资超过应收、应收逾期改为 `REJECT`；有超温读数却没有比较出在制度条数上限以内的，批准改为 `MANUAL_REVIEW`。理由第一条以「系统规则」开头。
- 确认时 risk-agent 先用自己的只读身份重读融资：状态、金额、更新时间和评估时不一样就 409 `PROPOSAL_STALE`。都对上才以确认人的身份调 scf-core 的 `/approval` 或 `/rejection`，`Idempotency-Key` 固定为 `risk-proposal-<id>`。
- 状态：`PENDING` → `DECIDING`（已抢到，正在调 scf-core）→ `CONFIRMED`；另有 `STALE`、`EXPIRED`。scf-core 超时或 5xx 时停在 `DECIDING`，同一个人用同一决定重试即可；scf-core 403 时退回 `PENDING`。
- 只支持审批与拒绝。放款仍走 scf-core 现有的“准备放款 + 运营内网确认”两步。

## 工具（T302）

| 工具 | 查哪里 | 说明 |
|---|---|---|
| `getReceivable`、`getOrder`、`getGoodsReceipt`、`getFinancing` | scf-core | 角色 `RISK_AGENT` 只读；订单给出批次号 `batchNo` |
| `getBatchTemperature` | iot-ingest `GET /api/iot/batches/{id}/windows` | 按批次汇总 10 分钟窗口：温度区间、超出 2-8°C 的读数与窗口、存证状态计数 |
| `verifyBatchAnchors` | iot-ingest + ledger | 每个窗口的 Merkle Root 与链上比对，超温窗口优先，最多 50 个；不重算原始文件（那是 `make iot-batch-verify`） |
| `getLatestReconciliation`、`arbitrateDiscrepancy` | reconcile | 最近一次四方对账的差异。可选传入 `receivableId`，按中国业务日期标注缺付款是否到期，统计全量差异中的未到期条数。scf-core 查询失败时，缺付款标为 `UNKNOWN`。仲裁工具返回某条差异的链上核验结论 |
| `askPolicy` | knowledge | 制度、合同问答，只用链上校验通过的文档，带引用；没依据就拒答 |
| `compareWithLimit` | 不查外部，纯计算 | 实际值与制度上限精确比较，返回高于、等于、低于；参与比较的数必须来自本次其他工具的结果，才能当依据（ADR-0036） |

列表类结果最多 20 条，引用原文截到 200 字，免得撑大提示词。

## 加一个工具

1. 在实现 `RiskTool` 的 Spring Bean 里写一个普通方法，加 `@Tool(name, description)`、参数加 `@ToolParam(description)`，再加 `@ToolAccess(AccessLevel.READ_ONLY)`。
2. 失败时抛 `AgentToolException("给模型看的简短原因")`；别的异常模型只会看到 `internal error`。
3. 把名字加进 `allowed-tools`。

写操作（审批、放款）不做成工具：Agent 只给建议，由资金方在上面的确认接口确认后，risk-agent 才以确认人身份调 scf-core（T303）。`ToolIsolationTest` 检查工具类拿不到确认相关的类。

## 测试

`make verify` 用假模型和假下游运行单元与 API 测试。云端执行 `./mvnw -B -pl services/risk-agent -am verify`，由 Testcontainers 启动 MySQL 8.4，验证 `FinancingReviewIT` 的评估关联、快照和并发确认，以及 `AgentAuditIT` 的幂等、租约、事务回滚、上链重试与核验。真实千问（单工具、融资评估串多次工具调用、按建议格式作答）：

```bash
./mvnw -pl services/risk-agent verify -Dit.test='RiskAgentLiveIT,FinancingReviewLiveIT' -Dtest=NoSuch -Dsurefire.failIfNoSpecifiedTests=false -Dtrustscf.ai.live=true
```

`src/test/.../learning/HandRolledToolLoop.java` 是约 100 行的手写工具循环，可和 Spring AI 版对照着读。

## 提示词注入防护（T305，ADR-0020）

每个工具结果进模型前都经过 `PromptInjectionGuard`（`ToolRegistry` 固定套上，不能配置关掉）：

- 删除不可见字符（零宽、双向控制、Unicode 标签字符），把 `<|im_start|>`、`[INST]`、`</tool_response>` 等对话模板标记换成 `[removed token]`；
- 识别五类注入写法（忽略指令、角色改写、伪系统提示、对助手下命令、要求隐瞒）；命中时结果变成 `{"securityNotice", "signals", "data"}`，数据原样保留，提示模型这是数据、照常完成任务并向用户指出；
- 命中时打一行 WARN（工具名、信号、结果哈希），不打原文。
- 运行详情每步的 `injectionSignals` 列出该步命中的信号（T604，没命中为空数组），演示网页据此把那一步标红。它不进运行摘要：信封本身已在 `resultSha256` 里。

注入用例在 `src/test/resources/injection/cases.json`。真实模型复跑：

```bash
./mvnw -pl services/risk-agent verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false \
  -Dit.test=PromptInjectionLiveIT -Dtrustscf.ai.live=true   # 结果写到 target/injection-live-report.txt
```

## 风控 Agent 评测（T306，ADR-0021）

`make agent-eval` 使用真实模型、内存审计和本地 HTTP 合成夹具。需要 JDK 25 和所选候选与裁判的 Key。默认千问，跑全部 31 条任务各一次，关闭裁判。命令只选中 `AgentEvalIT`，常规验证和集成测试会跳过该评测。

```sh
make agent-eval
make agent-eval ARGS="--tasks R-01,BOUNDARY --out target/agent-eval-debug"
make agent-eval ARGS="--models qwen,deepseek,openai --repeat 3 --judge openai --alt-judge qwen"
```

| 参数 | 默认 | 说明 |
|---|---|---|
| `--models` | `qwen` | 逗号分隔，支持 `qwen,deepseek,openai,claude` |
| `--tasks` | 全部 | 逗号分隔的任务 ID 或类别 |
| `--repeat` | `1` | 每家模型对每题的尝试次数 |
| `--concurrency` | `2` | 同时运行的任务数，含每条任务的裁判调用 |
| `--temperature` / `--seed` | 服务配置 | 覆盖请求温度和种子，`default` 表示留给厂商默认 |
| `--judge` / `--alt-judge` | 无 | 候选与主裁判同家时，必须指定一家不同的备用裁判 |
| `--out` | `target/agent-eval` | 输出目录，相对路径以仓库根目录为准 |

`results.json` 包含每次运行的工具调用、参数、回答、建议和检查结果。 `--repeat` 大于 1 时，报告给出同题多次运行的一致性（ADR-0035）。`summary.json` 与 `report.md` 汇总模型指标、重复全过的任务、裁判分歧和失败类型。规则通过率低或单次模型调用失败仍会产生报告，缺 Key、任务集格式错误和裁判配置冲突会让命令退出。
