# ADR-0006 scf-core 的幂等、并发控制与上链投递

- 状态：已决定（待人评审 PR 后生效）
- 日期：2026-12-09
- 关联任务：T105、T106

## 背景

- scf-core 管订单、收货、应收账款（T105）与融资（T106）。应收账款每次状态变更都要经 ledger 的 `recordStateChange` 留痕上链（ADR-0002），而 ledger 或链不可用时业务不能停。
- 外部入口必须幂等（AGENTS.md 第 7 节）：网关或客户端超时重试同一请求，不能确权两次、生成两张应收账款。
- 同一笔应收账款可能被并发修改（买方确权与供应商撤销同时到达、同一请求被重放、多副本部署），只能成功一次。
- T102 已提供 ledger 的 HTTP 受理接口：ledger 自己的消息表按（业务键，requestId）去重后再上链。但如果 ledger 不可用，或 scf-core 在调用之前退出，事件根本到不了 ledger，所以 scf-core 需要自己的本地消息表（outbox）。
- 只有 2 核 4 GB 的 dev-aws，能少一个依赖就少一个。

## 备选方案

### 1. 单条记录的并发控制

| 方案 | 优点 | 缺点 |
|---|---|---|
| A 乐观锁：`version` 列 + MyBatis-Plus `OptimisticLockerInnerInterceptor`，`UPDATE … WHERE id=? AND version=?` | 不加锁等待，冲突时立即失败；只依赖本库；与本地事务同生共死；冲突少时吞吐最好 | 冲突时调用方要重读重试；只能保护一行 |
| B Redis 分布式锁（`SET NX PX` / Redisson）包住“读-判断-写” | 能保护跨多行、跨服务的临界区 | 多一个依赖与故障点；锁过期与 GC 停顿会让两个持有者同时进入，仍需数据库层兜底（fencing）；锁与事务不同生命周期 |
| C 悲观锁：`SELECT … FOR UPDATE` | 语义简单 | 持锁跨越整个事务，长事务下阻塞；容易与其他行锁形成死锁 |
| D 条件更新：`UPDATE … SET status=? WHERE id=? AND status=?` | 无需 version 列 | 只比较状态，状态走开又回来（融资被拒回到 CONFIRMED）时会误判；不能保护金额等其他字段 |

### 2. 请求幂等

| 方案 | 优点 | 缺点 |
|---|---|---|
| A `command_log` 表：`request_id` 主键，与业务更新、outbox 在同一事务写入；同一 id 再来返回同一结果 | 持久、与业务原子提交；并发重复在主键上排队，输的一方回滚后读到赢家的结果；能检测“同一 id 换了参数” | 每个命令多一行写入 |
| B common-idempotency：Redis 两阶段占位 + `idempotency_record` 唯一索引 | 重复请求在进入业务前就被挡住 | 重复请求得到 409 而不是原结果；多 Redis 依赖；对单行状态机来说，A 的主键已经足够 |

### 3. 上链投递

| 方案 | 优点 | 缺点 |
|---|---|---|
| A 本地 outbox：状态变更与 outbox 行同一事务写入；后台任务在事务外调用 ledger 受理接口，失败按退避重试 | 业务不受 ledger 可用性影响；提交后进程退出也不丢；request id = outbox 行 id，重发由 ledger 与合约去重 | 最终一致，有投递延迟；多一个后台任务 |
| B 事务内同步调用 ledger | 简单，立刻知道结果 | ledger 不可用时业务失败；调用成功但本地事务回滚会留下“链上有、库里没有”的脏数据 |
| C 事务提交后调用（`afterCommit`） | 不阻塞事务 | 提交后、调用前进程退出就永远丢了 |
| D Kafka + CDC（Debezium 读 binlog） | 吞吐高、与业务代码解耦 | 要多部署 Kafka Connect；dev-aws 内存不够；P1 体量不需要 |

### 4. 融资事件留痕（T106）

| 方案 | 优点 | 代价 |
|---|---|---|
| A 每笔融资复用应收账款状态合约 | 可沿用状态变更投递和合约迁移校验 | 需要补造买方确权等前置事件。链上账款数量会虚增，T107 对账需额外识别这些键。融资金额和账款归属也无法用状态迁移证明。 |
| B 使用 `anchorHash` 对放款和结清事件存证（选定） | 账款状态仍按真实 `RCV-<id>` 对账。每笔融资事件带独立哈希，可核验原文中的金额、账款号和确认 ID，兼容现有账本接口。 | 需要定义规范化格式、保留原文，并为已有 outbox 增加一种投递类型。 |

## 决策

1. **单行状态变更用乐观锁（1A）**，应收账款与订单都有 `version` 列。冲突返回 409 `SCF.CONCURRENT_UPDATE`，客户端重读后可用同一 request id 重试。
2. **请求幂等用 `command_log`（2A）**：客户端在 `Idempotency-Key` 头里给 request id（与 common-idempotency 同一个头、同一字符规则），`request_id` 主键先于业务更新写入，同一事务提交。同 id 同参数返回原结果并带 `Idempotent-Replayed: true`；同 id 不同命令或参数返回 409 `SCF.REQUEST_ID_CONFLICT`。scf-core 不引入 Redis。
3. **上链用本地 outbox（3A）**：`ledger_outbox` 行与状态变更同事务写入，发给 ledger 的 requestId 为 `scf-core-outbox-<行 id>`（ADR-0002“requestId 取调用方消息表行 ID”）。后台任务按租约认领（条件 UPDATE + `lease_generation` 防护令牌），在事务外调用 `POST /api/ledger/state-changes`：
   - 2xx：标 `DELIVERED`，记下 ledger 消息 id（之后由 ledger 的消息表负责上链）；
   - 400/409/422：业务拒绝，标 `FAILED`，不重试，记错误码等人处理；
   - 其他（连接失败、超时、5xx、429、404）：保持 `PENDING`，退避 2s 起翻倍、上限 5 分钟，**不设最大次数**：从 scf-core 看传输失败都是暂时的，放弃就等于永远不上链。
   - 同一应收账款的 `STATE_CHANGE` 按行 id 顺序投递。前一条状态变更仍为 `PENDING`（含投递中）时，后一条继续等待，以保证链上 CAS 的顺序。
   - `ANCHOR` 经 `POST /api/ledger/anchors` 受理，与状态变更共用租约和退避。每个事件有独立的业务键，按业务键与哈希幂等重试，可独立投递。
4. **分布式锁的适用场景**：保护跨多行或跨服务的不变量，且无法写成一条条件 UPDATE 时才用，并且必须有数据库层兜底（唯一约束、版本号或条件更新）。T106 的融资额度扣减采用下文的条件更新。
5. scf-core 的状态表与 ledger 合约逐项一致（单测锁定），保证本地提交的变更在链上一定合法。

### 额度扣减（T106）

- 可融资上限为应收账款面额，金额沿用该应收账款币种。MySQL 生成列 `financing_remaining` 等于 `amount - financing_committed`，新增列的默认值也适用于 V1 已有记录。提交申请时执行一条 `UPDATE receivable SET financing_committed = financing_committed + ? WHERE id = ? AND financing_remaining >= ? AND status IN (...)`。InnoDB 在行锁下按当前值判断条件，两笔并发申请无法同时占用同一份额度。
- 申请预占额度，拒绝退回预占。放款后金额永久计入累计融资，即使该笔融资已结清。到期的待确认申请继续占额，可用新幂等键重新准备，或拒绝后释放。申请业务号在单笔应收账款内由唯一键约束，插入冲突返回 `SCF.DUPLICATE_FINANCING_APPLICATION` 并回滚预占。扣额条件不成立时，使用当前读识别已有业务号，包括原申请已用完额度的情况。
- 同一应收账款的融资共用一行锁。申请由额度 UPDATE 拿锁，其余融资命令先用主键 `SELECT … FOR UPDATE` 拿锁，再读取并更新融资记录。这样首次放款和最后一笔融资关闭的判断与申请串行，父状态仍通过 T105 的乐观锁更新。事务内只有本库操作。
- 应收账款键 `RCV-<id>` 保留聚合状态。首笔申请推进到 `FINANCING_REQUESTED`，首笔放款推进到 `FINANCED`。全部申请被拒且没有放过款时回到 `CONFIRMED`。放过款且所有融资均已结清或拒绝时推进到 `SETTLED`，关闭此账款的后续申请。
- 放款和结清各写一条 `ANCHOR`，业务键分别为 `FIN-<id>:DISBURSED` 和 `FIN-<id>:SETTLED`。融资申请和拒绝保存在 scf-core，父账款的聚合状态按上一条更新。
- 规范化事件按顺序写八行，依次是固定版本 `trustscf.financing.v1`、事件类型、融资号、应收账款号、两位小数的十进制金额、币种、实际使用的确认 ID、UTC 事件时间（ISO 8601，固定三位毫秒）。行用 LF 分隔，末尾无换行，对 UTF-8 字节取 SHA-256。业务事务将原文和哈希同时保留在 `ledger_outbox`，只向 ledger 提交业务键和哈希。日后归档 outbox 时须保留这些事件原文。
- V3 将现有 outbox 行识别为 `STATE_CHANGE`。如果部署过 T106 早期版本，迁移将其中尚待发送的 `FIN-<id>` 状态迁移标为 `FAILED`。已投递的旧记录保留供核对，旧事件补锚需单独对账。
- 审批后可准备待确认放款。运营人员通过内部接口提交该次准备生成的 ID，服务校验专用凭据、融资状态、当前确认 ID 和截止时间。到达截止时间即过期。新准备保留旧记录供原幂等键重放，旧确认 ID 无法触发放款。凭据由运营人员保管，网关拒绝转发确认接口。

## 后果

- 业务写入只依赖本库，ledger、链宕机时下单、收货、确权照常；恢复后自动补链。代价是最终一致：查询链上历史可能比本地状态晚几秒到几分钟。
- 并发冲突对调用方可见（409），由调用方重读重试；冲突率高（同一行被频繁写）时乐观锁会大量失败，届时再评估排队或悲观锁。
- `FAILED` 行需要人处理（scf-core 与链的状态不一致，通常是 bug 或有人绕过 scf-core 写链）。P1 只记日志与错误码；运维接口与告警由 T615 补上（ADR-0039）。
- 投递成功只代表 ledger 已入库，不代表已上链；链上是否成功看 ledger 的消息状态（`/api/ledger/internal/messages/{id}`）。ledger 侧按 CAS 拒绝的变更（`STATE_MISMATCH`）目前不回传 scf-core，T107 对账时发现。
- ADR-005 设想的 Kafka 事件 `trustscf.scf.receivable-state-changed` 本任务不发（验收标准只要求经 ledger 留痕）；T107 对账需要时，在同一张 outbox 上加一种投递目标即可，事务写入方式不变。
- 服务发现：P1 用 `TRUSTSCF_SCF_LEDGER_BASE_URL` 直连 ledger；接入 Nacos 发现时只改 `RestClient` 的构造，客户端接口不变。
- 何时重新评估：单库写入成为瓶颈、需要跨服务事务、或 outbox 积压明显时，考虑 CDC（3D）。

## 验证

| 验证内容 | 测试 | 运行方式 |
|---|---|---|
| 应收账款 6×6 全部转换（合法与非法），并与 ledger 合约的表逐项一致；订单 4×4 | `ReceivableStatusTest`、`OrderStatusTest` | `make verify` |
| 非法转换不写库、乐观锁失败不写 outbox | `ReceivableServiceTest`、`OrderServiceTest` | `make verify` |
| request id 重放、换命令冲突、并发重复回滚后按重放回答 | `CommandExecutorTest` | `make verify` |
| 投递成功、业务拒绝不重试、不可用退避、被别的 worker 认领则跳过 | `OutboxDispatcherTest` | `make verify` |
| HTTP 状态码分类（200/202、400/409/422、其他、连接拒绝） | `HttpLedgerClientTest` | `make verify` |
| 16 线程并发确权只成功一次、确权与撤销并发只成一个合法序列、同一请求 8 路并发只应用一次 | `ScfCoreIT`（真实 MySQL 8.4） | `make test-integration` |
| ledger 不可用时业务成功、按退避重试、恢复后按顺序补链 | `ScfCoreIT` | `make test-integration` |
| 提交后、投递前进程退出：新进程启动后补链；投递中退出：租约到期重发，ledger 去重 | `ScfCoreIT` | `make test-integration` |
| 多路融资申请共享额度、业务号去重、确认绕过与超时、并发确认、重放、应收账款状态顺序和融资事件哈希核验 | `ScfCoreIT`（真实 MySQL 8.4） | `make test-integration` |
| 锚定请求的 HTTP 格式、冲突处理和退避后的稳定重放 | `HttpLedgerClientTest`、`OutboxDispatcherTest` | `make verify` |
| 运营凭据、确认截止时间的毫秒边界和最后一笔融资关闭后的账款状态 | `FinancingServiceTest` | `make verify` |
