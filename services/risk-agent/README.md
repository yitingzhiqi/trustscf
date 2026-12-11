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
| `TRUSTSCF_RISK_AGENT_PROVIDER` | 空 = `trustscf.ai.default-chat-provider`（千问） | `QWEN` / `CLAUDE` / `OPENAI` |
| `trustscf.risk-agent.max-turns` / `max-tokens` | 6 / 1024 | 每次运行最多调模型几次（含最后回答）；每次的输出上限 |
| `trustscf.risk-agent.allowed-tools` | `getReceivable` | 白名单。写错名字或列入写工具，服务启动失败 |
| `TRUSTSCF_DASHSCOPE_API_KEY` 等 | | 见 `services/common-ai/README.md` |

## 加一个工具

1. 在实现 `RiskTool` 的 Spring Bean 里写一个普通方法，加 `@Tool(name, description)`、参数加 `@ToolParam(description)`，再加 `@ToolAccess(AccessLevel.READ_ONLY)`。
2. 失败时抛 `AgentToolException("给模型看的简短原因")`；别的异常模型只会看到 `internal error`。
3. 把名字加进 `allowed-tools`。

写操作（审批、放款）不做成工具：T303 起 Agent 只给建议，由人确认后经 scf-core 现有接口执行。

## 测试

`make verify` 用本地假模型、假 scf-core 跑。真实千问：

```bash
./mvnw -pl services/risk-agent verify -Dit.test=RiskAgentLiveIT -Dtest=NoSuch -Dsurefire.failIfNoSpecifiedTests=false -Dtrustscf.ai.live=true
```

`src/test/.../learning/HandRolledToolLoop.java` 是约 100 行的手写工具循环，可和 Spring AI 版对照着读。
