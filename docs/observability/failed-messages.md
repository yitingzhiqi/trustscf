# 失败消息处理

告警 `OutboxMessagesFailed` 触发，或 Grafana「等待运维处理的失败消息」大于 0 时按本页处理。设计理由见 [ADR-0039](../adr/0039-failed-message-operations.md)。

也可以在网页「后台管理 → 失败消息」里处理（T621），规则相同。下面是命令行做法。

## 1. 准备令牌

操作会记下令牌里的调用方 id，请用能认出是谁的 id，不要共用。

```bash
TOKEN=$(ROLES=OPERATOR services/gateway-edge/scripts/dev-token.sh ops-001)
GW=http://localhost:8080   # gateway-edge
api() { curl -sS -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' "$@" | jq; }
```

## 2. 看是哪条消息

```bash
api "$GW/api/ledger/ops/messages"          # ledger：默认列 FAILED 和 DEAD
api "$GW/api/scf/ops/outbox"               # scf-core：默认列 FAILED
api "$GW/api/ledger/ops/messages/42"       # 详情：最后一次错误、处理记录
```

一页默认 50 条、最多 500 条，下一页加 `?afterId=<上一页最后一条的 id>`。

## 3. 按错误处理

| 在哪 | 状态与错误码 | 意思 | 怎么办 |
|---|---|---|---|
| ledger | `DEAD`，`LEDGER.CHAIN_UNAVAILABLE` | 链长时间不可用，重试次数用完 | 确认链恢复，然后重放 |
| ledger | `DEAD`，`LEDGER.UNEXPECTED` | 程序错误，详情里的 `lastError` 是异常类名 | 按服务日志修好再重放 |
| ledger | `FAILED`，`LEDGER.STATE_MISMATCH` | 链上状态不是这条变更的起点 | 用 `GET /api/ledger/history/{业务键}` 看链上状态。缺了前一步就先补前一步，再从最早的一条开始重放 |
| ledger | `FAILED`，`LEDGER.HASH_CONFLICT` | 同一业务键已存了另一个哈希 | 重放没有用。核对原件：内容真的变了应当用新版本的键；确认无用后丢弃 |
| scf-core | `FAILED`，任意 `LEDGER.*` | ledger 拒绝了这条 | 先在 ledger 处理好同一业务键的消息，再重放 scf-core 这条 |

```bash
api -X POST "$GW/api/ledger/ops/messages/42/replay"
api -X POST "$GW/api/ledger/ops/messages/42/discard" -d '{"reason":"重复录入，正确的是 43"}'
```

ledger 的重放会立刻试一次，返回里的 `message.status` 就是结果。scf-core 的重放只是放回队列，约一秒后再看详情。

## 4. 注意

- 重放可以放心重复：消息沿用原来的幂等键，最多上链一次。
- 重放返回 409 且说 `is out of date`：同一业务键已有更晚的变更发出，补发旧的会让链上顺序错乱。核对链上历史后丢弃。
- 丢弃不能撤销。丢弃 `DEAD` 的状态变更会放行排在它后面的变更，那些变更很可能变成 `FAILED`，要接着处理。
- 处理完约 15 秒后计数刷新，告警随后消失。
