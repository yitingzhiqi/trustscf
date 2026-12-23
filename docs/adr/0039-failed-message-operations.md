# ADR-0039 失败消息的查看、重放与丢弃

- 状态：已决定
- 日期：2026-12-22
- 关联任务：[T615](../tasks/T615.md)

## 背景

两张本地消息表里有会停下来等人的消息：scf-core 的 `ledger_outbox` 里 `FAILED`（ledger 因业务原因拒绝），ledger 的 `ledger_message` 里 `FAILED`（合约规则拒绝）和 `DEAD`（重试 10 次仍失败）。此前只能查库，或在内网调 ledger 的内部重放接口；没有告警，也不记录是谁处理的（P1 复盘 R8）。

ADR-0002 把运维接口放进 `/api/ledger/internal/`，因为当时网关只有粗粒度授权。T112 之后令牌带角色，这个前提变了。

## 备选方案

**1. 接口放哪、怎么授权**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A 留在 `/internal/`，靠内网隔离 | 不改动 | 不知道是谁操作的；人要先进内网 |
| B 经网关，要求 JWT 带 `OPERATOR` 角色（选中） | 沿用 T112 的授权方式；操作人就是令牌的 `sub`，能写进记录 | 多一个对外可达的写接口，授权必须有测试 |
| C 新建统一的运维服务 | 一处看全部消息 | 要跨服务读库或再转一层；概览限定不超过 9 个服务 |

**2. 哪些 `FAILED` 可以重放**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A 一律不可以 | 最安全 | 状态不符的原因修好后，消息仍补不上 |
| B 一律可以，靠合约兜底 | 最简单 | 不安全，见下 |
| C 只在原因可能消失、且没有被后来的变更越过时可以（选中） | 能恢复，也不会乱序 | 规则多一条，要说清楚 |

B 的问题：合约做的是“当前状态等于 `from` 才改”。应收账款的状态会走回头路，融资被拒后回到 `CONFIRMED`。一条很久以前失败的 `CONFIRMED → FINANCING_REQUESTED`，在账款又回到 `CONFIRMED` 时重放，合约会放行，链上就多出一次没有发生的申请。

## 决策

- 接口：scf-core `/api/scf/ops/outbox`，ledger `/api/ledger/ops/messages`。各有列表、详情、`POST /{id}/replay`、`POST /{id}/discard`。都要 `OPERATOR` 角色，没有调用方 401，没有角色 403。原来的 `POST /api/ledger/internal/messages/{id}/replay` 删除，避免绕过操作记录；内部的查询接口保留，服务间与演示在用。
- 重放规则：

| 消息 | 可以重放的条件 |
|---|---|
| ledger `DEAD` | 总是可以。它会挡住同键的后续变更，不会被越过 |
| ledger `FAILED` | 错误是 `STATE_MISMATCH`，且同键没有更晚的状态变更处于 `PENDING`、`DEAD`、`SUCCEEDED`。哈希冲突、非法迁移、request id 冲突重放也不会变 |
| scf-core `FAILED` 状态变更 | 同键没有更晚的状态变更处于 `PENDING`、`DELIVERED` |
| scf-core `FAILED` 锚定 | 总是可以，锚定之间没有顺序 |
| scf-core `LEGACY_FINANCING_STATE_CHANGE` | 不可以，这是 V3 迁移停掉的旧格式 |

- 重放沿用原来的行和幂等键（outbox 行 id、业务键加 request id、业务键加哈希），所以重放多少次都最多上链一次。重试次数清零，租约代数加一，旧 worker 的结果写不进来。
- 丢弃：只对 `FAILED`、`DEAD`，必须写原因，新状态 `DISCARDED` 是终态。ledger 对已丢弃消息的重复提交返回 409 `LEDGER.MESSAGE_DISCARDED`。不能沿用它原来的错误码：`CHAIN_UNAVAILABLE` 是 503，调用方会一直重试。
- 并发：操作在一个事务里先用 `SELECT … FOR UPDATE` 锁住同一业务键的全部消息，再判断、改状态、写记录。锁住期间后台 worker 领不走这些行，也插不进同键的新行，“没有更晚的变更”在提交前一直成立。
- 幂等：重放已在排队的消息、丢弃已丢弃的消息都返回当前状态，不新增记录。
- 操作记录：`ledger_message_operation`、`ledger_outbox_operation` 只插入，存操作人、动作、原因、操作前的状态与错误码，与状态变化同事务。
- 告警：新增 gauge `trustscf_outbox_failed{outbox,status}`，大于 0 持续 1 分钟触发 `OutboxMessagesFailed`。丢弃之后不再计数，所以告警能归零，不会长期亮着没人看。

## 后果

- 运维拿一个带 `OPERATOR` 的短期令牌就能处理，不用进内网，也不用改库。处理步骤见 [失败消息处理](../observability/failed-messages.md)。
- `OPERATOR` 不能读订单、应收，也不能放款。放款确认仍用单独的运营凭据（ADR-0006）。
- 两个服务各处理各的消息。应收账款的状态不符要先在 ledger 重放，再在 scf-core 重放，顺序反了只会再次收到同样的拒绝。
- 丢弃不可撤销。丢弃 `DEAD` 状态变更会放行它挡住的后续变更，那些变更很可能因状态不符变成 `FAILED`。
- 没有覆盖：knowledge 与 risk-agent 被 ledger 拒绝的存证（`REJECTED`）、reconcile 跳过的坏消息。前两者的消息就是业务行本身，后者目前只记日志。出现真实案例时再扩展。
- 重新评估：失败消息多到要批量处理时，或需要双人复核丢弃时。

## 验证

| 内容 | 测试 | 运行方式 |
|---|---|---|
| 每种状态与错误码能否重放、丢弃，记录内容，重复操作不重复记录 | `LedgerMessageOperationsTest`、`OutboxOperationsTest` | `make verify` |
| 非运维角色访问每个接口都是 403，缺调用方 401，丢弃必须有原因 | `LedgerOperationsControllerTest`、`AccessControlTest` | `make verify` |
| 失败计数刷新失败时保留旧值 | 两个 `OutboxMetricsTest` | `make verify` |
| 真实 MySQL：死信重放上链、并发重放只记一次、原因修好前后各重放一次、被越过时拒绝、丢弃后正确哈希能存证、丢弃放行后续变更 | `LedgerServiceIT`、`ScfCoreIT` | `make test-integration` |
| 告警规则语法 | `promtool check rules` | 云端会话 |
