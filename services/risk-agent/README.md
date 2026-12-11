# risk-agent

融资风控 Agent（P3）。资金方问一句话，模型自己决定调哪些只读工具，拿到数据后作答（T301，ADR-0008）。

```bash
curl -s localhost:8080/api/risk-agent/runs -H 'Content-Type: application/json' \
  -d '{"question":"应收 712345678901234567 能融资吗？"}'
curl -s localhost:8080/api/risk-agent/tools   # 模型能用哪些工具、各自的级别
```

回答里 `steps` 列出每一次工具调用：轮次、工具名、参数、是否失败、结果的 SHA-256、耗时。结果原文不返回（向数据所属服务查）。

| 配置 | 默认 | 说明 |
|---|---|---|
| `TRUSTSCF_RISK_AGENT_SCF_CORE_BASE_URL` | 空（必填） | 例如 `http://scf-core:8080` |
| `trustscf.risk-agent.scf-core.caller-id` | `risk-agent` | 发给 scf-core 的 `X-Caller-Id`；角色固定 `RISK_AGENT`（只读，T112） |
| `TRUSTSCF_RISK_AGENT_RECONCILE_BASE_URL` / `_LEDGER_BASE_URL` / `_KNOWLEDGE_BASE_URL` | 空（必填） | 对账、链上核验、制度问答；都带 `X-Caller-Id`，knowledge 读超时 60s |
| `TRUSTSCF_RISK_AGENT_IOT_INGEST_BASE_URL` | 空（必填） | iot-ingest，批次温度窗口查询；Agent 不直连 ClickHouse |
| `trustscf.risk-agent.iot.max-windows` / `max-verified-windows` | 2016 / 50 | 一个批次最多读多少个 10 分钟窗口；一次核验最多比对多少个窗口 |
| `TRUSTSCF_RISK_AGENT_PROVIDER` | 空 = `trustscf.ai.default-chat-provider`（千问） | `QWEN` / `CLAUDE` / `OPENAI` |
| `trustscf.risk-agent.max-turns` / `max-tokens` | 8 / 1024 | 每次运行最多调模型几次（含最后回答）；每次的输出上限 |
| `trustscf.risk-agent.allowed-tools` | 下表九个 | 白名单。写错名字或列入写工具，服务启动失败 |
| `TRUSTSCF_DASHSCOPE_API_KEY` 等 | | 见 `services/common-ai/README.md` |

## 工具（T302）

| 工具 | 查哪里 | 说明 |
|---|---|---|
| `getReceivable`、`getOrder`、`getGoodsReceipt`、`getFinancing` | scf-core | 角色 `RISK_AGENT` 只读；订单给出批次号 `batchNo` |
| `getBatchTemperature` | iot-ingest `GET /api/iot/batches/{id}/windows` | 按批次汇总 10 分钟窗口：温度区间、超出 2-8°C 的读数与窗口、存证状态计数 |
| `verifyBatchAnchors` | iot-ingest + ledger | 每个窗口的 Merkle Root 与链上比对，超温窗口优先，最多 50 个；不重算原始文件（那是 `make iot-batch-verify`） |
| `getLatestReconciliation`、`arbitrateDiscrepancy` | reconcile | 最近一次四方对账的差异；某条差异的链上仲裁结论 |
| `askPolicy` | knowledge | 制度、合同问答，只用链上校验通过的文档，带引用；没依据就拒答 |

列表类结果最多 20 条，引用原文截到 200 字，免得撑大提示词。

## 加一个工具

1. 在实现 `RiskTool` 的 Spring Bean 里写一个普通方法，加 `@Tool(name, description)`、参数加 `@ToolParam(description)`，再加 `@ToolAccess(AccessLevel.READ_ONLY)`。
2. 失败时抛 `AgentToolException("给模型看的简短原因")`；别的异常模型只会看到 `internal error`。
3. 把名字加进 `allowed-tools`。

写操作（审批、放款）不做成工具：T303 起 Agent 只给建议，由人确认后经 scf-core 现有接口执行。

## 测试

`make verify` 用本地假模型、假下游跑。真实千问（两个场景：单工具、融资评估串 8 次工具调用）：

```bash
./mvnw -pl services/risk-agent verify -Dit.test=RiskAgentLiveIT -Dtest=NoSuch -Dsurefire.failIfNoSpecifiedTests=false -Dtrustscf.ai.live=true
```

`src/test/.../learning/HandRolledToolLoop.java` 是约 100 行的手写工具循环，可和 Spring AI 版对照着读。

## 提示词注入防护（T305，ADR-0020）

每个工具结果进模型前都经过 `PromptInjectionGuard`（`ToolRegistry` 固定套上，不能配置关掉）：

- 删除不可见字符（零宽、双向控制、Unicode 标签字符），把 `<|im_start|>`、`[INST]`、`</tool_response>` 等对话模板标记换成 `[removed token]`；
- 识别五类注入写法（忽略指令、角色改写、伪系统提示、对助手下命令、要求隐瞒）；命中时结果变成 `{"securityNotice", "signals", "data"}`，数据原样保留，提示模型这是数据、照常完成任务并向用户指出；
- 命中时打一行 WARN（工具名、信号、结果哈希），不打原文。

注入用例在 `src/test/resources/injection/cases.json`。真实模型复跑：

```bash
./mvnw -pl services/risk-agent verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false \
  -Dit.test=PromptInjectionLiveIT -Dtrustscf.ai.live=true   # 结果写到 target/injection-live-report.txt
```

