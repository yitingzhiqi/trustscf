# ADR-0013 四方对账的数据来源、哈希规则、幂等与链上裁定

- 状态：已决定（待人评审 PR 后生效）
- 日期：2026-12-09
- 关联任务：T107

## 背景

- US-3 要把订单、收货、发票、付款四类凭据按批次匹配，输出差异清单，并能用链上存证裁定“哪份记录被改过”。
- 四类凭据来自四个来源方（买方、物流、卖方、金融机构）。scf-core 只有订单和收货，没有发票和付款；按 ADR-005，reconcile 不能直连 scf-core 的库。
- 链上只放哈希（AGENTS.md 第 7 节）。事后能否裁定，取决于“存证时”与“裁定时”算出的哈希是否逐字节一致，所以哈希规则必须一次定死，存证方与核验方用同一份代码。
- 对账要能重复执行，结果幂等；外部入口必须幂等（AGENTS.md 第 7 节）。

## 备选方案

| 决策点 | 方案 | 优点 | 缺点 |
|---|---|---|---|
| 数据来源 | A. 来源方把凭据推给 reconcile 的 API（选） | 四类凭据同一入口；不依赖 scf-core 是否有发票/付款；合成数据脚本可直接模拟四个来源方 | 订单与收货在 scf-core 里还有一份，P1 不自动同步 |
| | B. reconcile 调 scf-core API 拉订单和收货，发票付款另走 API | 订单收货不用重复录入 | 两条入口两套口径；scf-core 要新增查询接口（超出 T107 范围） |
| 哈希规则 | A. 规范化 JSON（键字典序、无空白、金额定点字符串）+ SHA-256（选） | 人能读、跨语言好复现、和任务文件一致 | 要自己写规范化（不能直接用 Jackson 默认输出） |
| | B. 字段按固定顺序拼接成字符串 | 实现最简单 | 加字段就破坏旧哈希；分隔符要转义 |
| 规则放哪 | A. `services/reconcile-api` 模块，服务和脚本共用（选） | 只有一份实现，不可能两边不一致；符合 ADR-005（`*-api` 可被依赖） | 多一个模块 |
| | B. 文档写规则，两边各写一份 | 少一个模块 | 两份实现迟早漂移，漂移后所有证据作废 |
| 对账幂等 | A. 按“批次 + 输入指纹”唯一，指纹 = 全部凭据版本（类型:单号:哈希，排序后）的 SHA-256（选） | 输入不变就返回同一次结果，并发也只产生一行（唯一索引兜底）；输入变了自动得到新结果，旧结果保留为历史 | 每次运行都要读全批次算指纹（P5 大批量时再优化） |
| | B. 每次运行覆盖上一次结果 | 表小 | 结果会“变”，没有历史，并发覆盖难排查 |
| | C. 要求 `Idempotency-Key` 头 | 与 scf-core 一致 | 同一输入换个 key 就会再算一遍；自然键已足够 |

## 决策

1. **数据来源**：来源方经 `POST /api/reconcile/batches/{批次}/documents` 推送凭据，reconcile 自己存（库 `trustscf_reconcile`），不读 scf-core。与 scf-core 订单收货的自动同步留到需要时（T109 演示或之后）再做，届时走 scf-core API 或事件。
2. **凭据版本**：按 `(批次, 类型, 单号, 规范化哈希)` 唯一。同一内容重复提交是幂等的空操作；同一单号出现不同内容时两份都保留，作为争议（`CONFLICTING_VERSIONS`）。来源方属于哈希内容：同一单号由另一方提交不同内容，同样是争议。
3. **哈希规则**（实现：`reconcile-api` 的 `DocumentHashing`，详见 `docs/reconcile/matching-rules.md` 第 4 节）：规范化 JSON → UTF-8 → SHA-256；业务键固定为 `recon:<批次号>:<凭据类型>:<凭据号>`。服务端总是自己从字段算哈希，不接受客户端传入的哈希。
4. **事前存证**：由来源方（P1 由合成数据脚本模拟）在注入差异或篡改之前，对每份原件调用 ledger `anchorHash`。reconcile 自己不存证：它收到的可能已经是被改过的版本。
5. **对账运行**：`POST /api/reconcile/batches/{批次}/runs` 按方案 A 幂等；新结果返回 201，命中已有结果返回 200 和 `replayed: true`。
6. **裁定**：对一条差异（或一个单号的全部版本），按同一规则从库里字段**重新计算**哈希（不信任库里的哈希列），逐份调用 ledger `verifyHash`。任一份 `MISMATCH` → `TAMPERED`（那份就是被改过的）；否则任一份 `NOT_ANCHORED` → `UNDECIDABLE`（无法裁定）；全部 `MATCH` → `AUTHENTIC`（差异是真实业务差异）。裁定只读、不落库，天然幂等；ledger 不可用时返回 503，不影响提交与对账。

## 后果

- 好处：存证与核验共用一份规则代码；对账结果可重复、可追溯；ledger 故障只影响裁定。
- 代价：订单与收货在 P1 由来源方重复提交一份；`DocumentHashing` 与 `ReconDocument` 的字段成为契约，改动会让历史哈希全部无法核验（要改只能加新版本键，例如 `recon2:`）。
- 何时重新评估：接入 scf-core 订单收货自动同步时；P5 大批量（单批数万凭据）时评估指纹计算与匹配的内存占用。

## 验证

- `DocumentHashingTest`：规范化 JSON 的确切字节、与 Python `hashlib` 独立算出的 SHA-256 一致、金额不同小数位等值时哈希相同。
- `ReconcilerTest`：每种差异类型一例，以及输入顺序打乱后结果完全相同。
- `ReconcileIT`（MySQL 8.4，Testcontainers）：重复提交与重复运行幂等、8 线程并发运行只产生一次结果、篡改/冲突版本/未存证/全部一致四种裁定、ledger 故障 503。
- 云端端到端：真实 ledger（`TRUSTSCF_LEDGER_CHAIN_MODE=IN_MEMORY`）+ reconcile + `make recon-datagen`，结果见 PR 描述。

## 补充：订单与收货由 scf-core 事件生成（T111，2026-12-11）

决策 1 当时把“订单收货自动同步”留到以后。T111 落地，用户选方案 A（2026-12-11）：

| 决策点 | 方案 | 区别 |
|---|---|---|
| 哪些凭据从事件来 | A. 只有订单、收货（选） | scf-core 本来就是这两份单据的出处；发票、付款不是它的单据，仍由卖方、资金方推送 |
| | B. 应收当发票、融资结清当付款，也从事件生成 | 演示可全自动；但融资金额 ≠ 发票金额，会报假的 `PAYMENT_AMOUNT_MISMATCH`，概念也混了 |
| 怎么送到 reconcile | A. scf-core 发 Kafka 业务事件，reconcile 订阅（选） | 与架构文档一致；scf-core 不认识 reconcile，以后风控 Agent 等也能订阅 |
| | B. scf-core 直接调 reconcile API | 少一个中间件；但 scf-core 要知道每个下游，下游挂了还要自己重试 |
| 谁来事前存证 | A. scf-core，在业务事务里写存证 outbox（选） | 符合决策 4“来源方存证”：存证时 reconcile 还没拿到数据，之后改 reconcile 库能被裁定出来 |
| | B. reconcile 收到事件时存证 | 实现少；但存的是 reconcile 收到的版本，决策 4 说过它不该自己存证 |

实现要点：

1. **事件契约放 `services/scf-core-api`**：主题名（`<env>.trustscf.scf.order-events`、`<env>.trustscf.scf.receivable-state-changed`）、事件 JSON（`OrderEvent`、`ReceivableStateChangedEvent`，带 `schemaVersion` 与 `eventId`），以及“事件 → 凭据”的映射 `OrderEventDocuments`。scf-core 用它算存证哈希，reconcile 用它生成凭据，两边是同一段代码，所以哈希一定相同（与“规则放哪”选 A 同理）。
2. **映射**：`ORDER_PLACED` → ORDER（单号 = 订单号，来源方 BUYER，数量、金额为下单值）；`GOODS_RECEIVED` → RECEIPT（单号 `GR-<收货 id>`，来源方 BUYER，因为在 scf-core 里是买方登记收货）；`issuedOn` 取事件时间的 UTC 日期；没有批次号的订单不产生凭据。
3. **批次号**：订单可带 `batchNo`，即 IoT 的 `batchId`，也是对账批次。字母表取两边交集 `[A-Za-z0-9][A-Za-z0-9_-]{0,39}`（IoT 不允许点，reconcile 最长 40、不允许冒号）。
4. **投递**：scf-core 在业务事务里同时写 `event_outbox`（事件）和 `ledger_outbox`（凭据存证，键 `recon:<批次>:<类型>:<单号>`），后台分别发 Kafka 与 ledger。Kafka 发送用幂等生产者、`acks=all`，同一主题同一键前一条没发出去时后一条等待，保证同一订单的事件有序。至少一次投递：崩溃后可能重发。事件发布跑在自己的线程上，不用 Spring 默认只有一个线程的 `@Scheduled` 调度器：否则 Kafka 故障时每次发送都要阻塞到超时，会拖住 ledger outbox 的投递（Codex 评审指出）。
5. **主题与分区**：scf-core 启动时只创建缺失的主题，用 broker 默认分区数，不声明分区数。原因是 P1 演示实测发现：若声明 3 个分区而主题已有 1 个，KafkaAdmin 会自动加分区，键会换分区（同一订单的事件可能乱序），已订阅的消费者在下次元数据刷新（默认 5 分钟）前也看不到新分区。分区数由运维在建主题时定，之后不改。reconcile 的消费组是 `<env>.reconcile`（不能用 `@KafkaListener` 的 id 当组名）。
6. **消费幂等**：reconcile 不另建“已处理事件表”，直接靠决策 2 的 `(批次, 类型, 单号, 哈希)` 唯一：同一事件再来一次，算出的凭据相同，返回“已存在”。解析失败或不合规的消息记日志后跳过（不重试），数据库故障则指数退避一直重试，分区停在原地等待。

后果：同一订单号的 ORDER/RECEIPT 只应来自事件；如果来源方又手工推一份内容不同的，会出现 `CONFLICTING_VERSIONS`，裁定时以 scf-core 存证为准。发布过的事件行目前不清理（与 `ledger_outbox` 一样，留作以后的运维任务）。

验证：`OrderEventDocumentsTest`、`BusinessEventsTest`、`EventDispatcherTest`（单测）；`ScfEventsIT`（MySQL + Kafka：事件按序进 Kafka、存证哈希等于映射出的凭据哈希、Kafka 暂停时业务请求照常成功且恢复后补发、非法批次号 400）；`ReconcileEventsIT`（事件生成的凭据裁定为 `AUTHENTIC`、重复投递不新增、坏消息跳过不阻塞后续）；P1 演示 C1 步骤。
