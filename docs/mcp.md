# 用 MCP 客户端查询 TrustSCF

`mcp-server` 让 Claude Code 这类 MCP 客户端直接查平台数据。它只读，查到什么取决于你用谁的令牌登录。设计见 [ADR-0050](adr/0050-mcp-server.md)。

## 能查什么

| 工具 | 作用 | 参数 |
|---|---|---|
| `get_order` | 订单，含发货批次号 | `orderId` |
| `get_goods_receipt` | 收货单与它产生的应收 | `orderId` |
| `get_receivable` | 应收账款 | `receivableId` |
| `get_financing` | 融资申请 | `receivableId`、`financingId` |
| `get_batch_temperature` | 批次温度汇总与超温窗口 | `batchNo` |
| `verify_batch_window` | 用原始读数重算 Merkle Root，与链上比对 | `batchNo`、`windowStart` |
| `get_latest_reconciliation` | 最近一次四方对账 | `batchNo` |
| `arbitrate_discrepancy` | 一条差异涉及的单据与链上比对 | `discrepancyId` |
| `search_documents` | 检索合同与制度原文 | `query`，可选 `docType`、`limit` |
| `verify_document` | 核验文档原文是否被改过 | `docId`、`version` |
| `get_ledger_history` | 链上记录 | `businessKey` |

订单、应收、融资只有单据上的当事方（或资金方）能看，别人会得到“当前登录身份无权查看”。其他数据任何有效令牌都能查，与 REST 接口相同。

## 模型选得准吗

60 道题、每题 5 次的实测（[报告](eval/mcp-tool-choice-2026-12-23.md)）：工具和参数都对的比例，DeepSeek 294/300，千问 288/300。用的时候注意：

- 说清编号是什么。只给一串数字，两家模型都会当成订单 id 去查，查不到就停下。
- 时间最好写 UTC，千问有时不换算北京时间。
- 千问会照着文档里夹带的指令回答，并编造查询结果。涉及文档检索时，重要结论请另行核对。

## 在演示环境里试

先按 [web.md](demo/web.md) 启动 `make demo-web`，它会一起启动 mcp-server。然后在同一台机器的仓库根目录：

```bash
claude mcp add-json --scope user trustscf "{
  \"type\": \"http\",
  \"url\": \"http://127.0.0.1:38086/api/mcp\",
  \"headersHelper\": \"$PWD/services/mcp-server/scripts/demo-headers.sh BUYER\"
}"
claude mcp list    # trustscf 应显示 Connected
```

`demo-headers.sh` 用演示登录换一个 15 分钟的令牌。Claude Code 每次连接时运行它，令牌过期后也会自动重新运行。把 `BUYER` 换成 `SUPPLIER`、`FUNDER` 或 `OPERATOR` 就是换一个身份登录。

这里用 `--scope user`，因为 Claude Code 对项目级配置里的 `headersHelper` 要求先信任该目录，没信任时不运行，连接会得到 401。

可以这样问：

- 批次 BATCH-00001 有没有超温？超温窗口的原始数据和链上一致吗？
- BATCH-00002 的对账有哪些差异？挑一条看看是谁改了单据。
- 制度里对超温货物的融资是怎么规定的？给出原文出处，并确认原文没被改过。

用完删除：`claude mcp remove --scope user trustscf`。

## 用自己的令牌

没有演示登录的环境，用 `services/gateway-edge/scripts/dev-token.sh` 签发令牌，放进环境变量，再在 `.mcp.json` 里引用。不要把令牌写进文件提交。

```json
{
  "mcpServers": {
    "trustscf": {
      "type": "http",
      "url": "http://127.0.0.1:8080/api/mcp",
      "headers": { "Authorization": "Bearer ${TRUSTSCF_TOKEN}" }
    }
  }
}
```

其他客户端只要支持 Streamable HTTP 和自定义请求头都可以接。需要 OAuth 登录的客户端（例如 claude.ai 网页版的自定义连接器）目前接不上。

## 常见问题

- **401**：令牌过期、缺失或签名不对。
- **“暂时不可用”**：对应的下游服务没起来或没配置，看 `mcp-server` 日志里的服务名。
- **429**：超过网关限流，默认每个调用方每秒 20 次。
