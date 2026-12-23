# 接口文档

每个 JSON 文件是一个服务的 OpenAPI 3.1 文档。在线浏览：<https://yitingzhiqi.github.io/trustscf/api-docs/>。

| 文件 | 服务 | 谁能调用 |
|---|---|---|
| `scf-core.json` | 订单、应收、融资 | 经 gateway-edge，带 JWT |
| `ledger.json` | 存证与链上核验 | 同上 |
| `iot-ingest.json` | 批次温度窗口与原文核验 | 同上，只开放 GET |
| `reconcile.json` | 四方对账与仲裁 | 同上 |
| `knowledge.json` | 文档导入、检索、问答 | 同上 |
| `risk-agent.json` | 融资评估与资金方确认 | 同上，仅资金方角色；审计核验报告仅 `OPERATOR` |
| `llm-gateway.json` | 模型网关 | 仅平台内部服务，带 `X-Caller-Id` |

mcp-server 说的是 MCP 协议，不是 REST，所以没有 OpenAPI 文档，工具清单见 [mcp.md](../mcp.md)。

**不要手改这些文件。** 它们由控制器代码生成（[ADR-0037](../adr/0037-openapi-from-controllers.md)）。改了接口之后：

```bash
make api-docs     # 重新生成，不起容器
git diff docs/api # 看一眼对外接口变了什么，再一起提交
```

忘记执行时，`make verify` 里该服务的 `OpenApiDocsTest` 会失败并提示这条命令。新接口必须写 `@Operation(summary = ...)`，否则测试同样失败。

网关拒绝转发的内部接口（放款运维确认、存证消息查询、设备公钥登记）不在文档里，由各服务 `OpenApiDocsTest` 的 `hide(...)` 列出。
