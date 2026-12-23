# Agent 审计核验

告警 `AgentAuditProblem` 或 `AgentAuditSweepStale` 触发时按本页处理。设计理由见 [ADR-0042](../adr/0042-agent-audit-sweep.md)。

## 1. 看报告

```bash
TOKEN=$(ROLES=OPERATOR services/gateway-edge/scripts/dev-token.sh ops-001)
GW=http://localhost:8080   # gateway-edge
api() { curl -sS -H "Authorization: Bearer $TOKEN" "$@" | jq; }

api "$GW/api/risk-agent/ops/audit-reports"       # 最近 20 份，新的在前
api "$GW/api/risk-agent/ops/audit-reports/42"    # 有问题的运行 id、库里与重算的哈希、链上结果
```

报告表和运行记录在同一个库里，能改记录的人也能改报告。怀疑数据库被人动过时，以 risk-agent 日志里的 `event=agent_audit_finding` 和 Prometheus 里的历史数值为准。

## 2. 按问题处理

| `problem` | 意思 | 怎么办 |
|---|---|---|
| `TAMPERED` | 记录和自己的摘要或链上哈希对不上；或者标成未完成，链上却有它的哈希 | 当作安全事件。先保留现场，不要改这一行。查 MySQL 审计日志或 binlog 找出是谁、什么时候改的，从备份取原记录对比。这次运行如果关联了融资建议，人工复核那笔融资 |
| `UNREADABLE` | 行里有本服务不会写入的值 | 同上。若刚回滚过 risk-agent 版本，先确认是不是新版本写的值 |
| `MISSING` | 融资建议还在，它引用的运行记录没了 | 同上，从备份找回 |
| `UNANCHORED` | 完成超过 15 分钟，链上仍没有哈希，无法证明它没被改过 | 多半是存证没送到。看该行的 `anchor_status`、`anchor_error`，再按[失败消息处理](failed-messages.md)查 ledger |

记录恢复后，下一次完整核验会让数字归零，告警随之消失。不想等一小时可以重启 risk-agent，启动一分钟后就会核验。

## 3. 核验没有按时完成

`AgentAuditSweepStale` 表示三小时没有完整核验。看 risk-agent 日志：

- `event=agent_audit_sweep` 且 `status=INCOMPLETE`：ledger 或链不可用，连续五次没有答复就提前结束。先恢复 ledger。
- `Agent audit sweep failed`：读写 MySQL 出错，看异常。
- 两种都没有：一次核验可能还没跑完，或者间隔配置大于三小时。

## 4. 本地开发

ledger 用内存链（`TRUSTSCF_LEDGER_CHAIN_MODE=IN_MEMORY`）时，重启 ledger 会丢掉全部存证，之前的运行都会报 `UNANCHORED`。这是预期现象。
