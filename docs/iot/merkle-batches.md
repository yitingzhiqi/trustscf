# IoT 批次 Merkle Root 与上链（T104）

一批冷链货物运输途中的遥测数据，按「发货批次 × 事件时间窗口」切成一个个小批，每个小批算一个 Merkle Root 经 ledger 上链，原文写入 SeaweedFS（S3 API）。之后任何一条原文被改、被删、被加，校验工具都能报出不一致。设计取舍见 [ADR-0012](../adr/0012-iot-batch-merkle-anchoring.md)，作业代码在 `flink-jobs/`（JDK 21，ADR-0003）。

## 1. 数据流

```
Kafka <env>.trustscf.iot.telemetry（iot-ingest 写入，格式见 telemetry-messages.md 第 3 节）
  → 在 Kafka source 内解析信封，从 rawPayload（设备签名的原始字节）读出读数   无效记录：丢弃并计数 invalidRecords
  → 事件时间 = 设备 ts；每个 Kafka 分区各自的水位线 = 该分区已见最大 ts − 2 分钟，source 取各分区最小值；
    某分区空闲 1 分钟后不再拖住水位线
  ├→ ClickHouse iot_telemetry_raw（每条读数，T007 表结构）
  └→ 按 batchId 分组 → 10 分钟滚动事件时间窗口（迟到数据：计数 lateReadings，不进入任何批次）
       → 去重、排序、算 Merkle Root、生成批次文件（BatchAssembler）
       → 写 S3（不存在才写）→ 调 ledger 上链（BatchAnchorer）
       → ClickHouse iot_batch_anchor（聚合 + 根 + 上链结果）
```

窗口长度 `ANCHOR_WINDOW`（默认 `PT10M`，须为整分钟且能整除一天）、乱序容忍 `WATERMARK_OUT_OF_ORDERNESS`（默认 `PT2M`）、空闲 `SOURCE_IDLENESS`（默认 `PT1M`）都来自环境变量。窗口按 UTC 整点对齐。

水位线必须在 source 里按分区生成：若在 source 之后统一生成，各分区会合成一个“已见最大时间”，追积压时跑得快的分区会提前关闭窗口，慢分区里本属于该窗口的读数就变成迟到数据。`IotBatchAnchorIT` 用 3 个分区复现了这一点：先只给两个分区数据，窗口不会触发，第三个分区的数据到了才触发。

## 2. 固定规则（改动会让链上已有的根全部失效）

| 项目 | 规则 |
|---|---|
| 批次范围 | 同一 `batchId`、`ts` 落在 `[窗口开始, 窗口结束)` 的读数 |
| 去重 | 按 `eventId`（`deviceId:seq`）去重。同一 `eventId` 出现多次时只保留一条；若字节不同，保留叶子哈希（无符号字节序）较小的那条，另一条计入 `conflicting_duplicate_count` |
| 叶子顺序 | 先按 `deviceId`（ASCII 字典序，即 Java `String.compareTo`），再按 `seq` 数值升序（`seq` 9 排在 10 前面） |
| 叶子数据 | `uint32_be(len(payload)) ‖ payload ‖ signature`：`payload` 是设备签名的原始字节（`rawPayload` 的 Base64 解码），`signature` 是 Ed25519 签名的原始字节。签名一起进叶子，所以链上的根同时锁住了“数据来源”的证据 |
| 哈希 | SHA-256，带 RFC 6962 的域分隔：叶子 = `SHA-256(0x00 ‖ 叶子数据)`，内部节点 = `SHA-256(0x01 ‖ 左 ‖ 右)` |
| 奇数个节点 | 某一层节点数为奇数时，最后一个节点**原样上移**到上一层，不复制。结果与 RFC 6962 的递归定义完全一致（单测对 1–100 个叶子逐一比对） |
| 单叶子 | 根 = 该叶子的哈希 |
| 空窗口 | 不会触发，不上链 |
| 根的表示 | 64 位小写十六进制，即 ledger 的 `hash` |

为什么不复制最后一个节点：比特币式的复制会让 `[a, b, c]` 与 `[a, b, c, c]` 得到同一个根（CVE-2012-2459），等于允许“多一条重复数据”而校验不出来。

## 3. 名字都能由批次号推出

| 用途 | 名字 | 例子 |
|---|---|---|
| ledger 业务键 | `IOT:<env>:<batchId>:<窗口开始 yyyyMMdd'T'HHmm'Z'>` | `IOT:dev:BATCH-00000:20261209T0800Z` |
| 对象键（桶 `S3_BUCKET`，默认 `trustscf-iot`） | `iot-batches/<env>/<batchId>/<窗口开始>.ndjson` | `iot-batches/dev/BATCH-00000/20261209T0800Z.ndjson` |

环境名最长 32 个字符、`batchId` 最长 64 个字符（`[A-Za-z0-9_-]`），业务键最长 115 个字符，满足 ledger 的 128 字符上限。`batchId` 不合规的读数在解析时就被丢弃（计入 `invalidRecords`）。

批次文件是 UTF-8 NDJSON，按叶子顺序一行一条：`{"eventId":"...","rawPayload":"<Base64>","signature":"<Base64>"}`。只存签名字节和签名，其余（读数字段、叶子、根）都从它们重算。iot-ingest 的接收时间 `receivedAt` 故意不存：重投的消息接收时间不同，存了文件就不再确定。

## 4. 幂等与一致性

| 环节 | 怎么保证重复执行无害 |
|---|---|
| 重算 | 窗口结果只取决于窗口内读数的**集合**，与到达顺序无关；同一集合重算得到同样的根和同样的文件字节 |
| 写 S3 | 先读：不存在才写；字节相同跳过；**字节不同则既不覆盖也不上链**，记 `OBJECT_CONFLICT`（已存的可能正是链上那个根的原文） |
| 上链 | ledger 按（业务键，哈希）去重；同一键已有别的哈希时返回 409 `LEDGER.HASH_CONFLICT`，记 `CONFLICT`，作业不失败 |
| ledger 不可达 | 重试 5 次（0.5 s 起翻倍）后让任务失败；Flink 从检查点恢复，窗口以相同内容再次触发 |
| ClickHouse | 两张表都是 `ReplacingMergeTree`，按幂等键排序（T007 约定），查询带 `FINAL` |

ledger 返回 202（链暂时不可用，ledger 自己会重试）时记 `PENDING`；`DEAD` 需要运维在 ledger 上 replay（`services/ledger/README.md`）。

**什么时候重算会不一致**：读数进入哪个窗口取决于水位线推进的时机。若某条读数在窗口已触发后才到（迟到），第一次计算时它不在批次里；从头重放时它可能和窗口内其他读数一起被读到，于是进入批次，根就变了。此时第 4 节的规则保证不会覆盖原文、不会上链第二个根，只在 `iot_batch_anchor` 里记 `OBJECT_CONFLICT`。同理，作业在**没有状态**的情况下重启（集群整体停机、没做 savepoint）会丢掉未触发窗口里已提交偏移之前的读数，导致该窗口上链的是不完整的批次。所以停作业一律用 stop-with-savepoint（见 `deploy/flink/README.md`）。

发现这两类问题的对账查询（原始表与批次表对比）：

```sql
SELECT b.batch_id, b.window_start, b.leaf_count, r.readings, b.anchor_status
FROM (SELECT * FROM iot_batch_anchor FINAL) AS b
LEFT JOIN (
    SELECT batch_id, toStartOfInterval(event_time, INTERVAL 10 MINUTE) AS window_start, uniqExact(event_id) AS readings
    FROM iot_telemetry_raw FINAL GROUP BY batch_id, window_start
) AS r USING (batch_id, window_start)
WHERE r.readings != b.leaf_count OR b.anchor_status != 'SUCCEEDED';
```

## 5. 校验工具

```bash
make verify-flink                       # 先构建 flink-jobs 的 jar（JDK 21）；SLF4J 另放在 target/verifier-lib/，不进作业 jar
export TRUSTSCF_ENV=dev S3_ENDPOINT=... S3_ACCESS_KEY=... S3_SECRET_KEY=... TRUSTSCF_LEDGER_URL=...
make iot-batch-verify ARGS="--batch BATCH-00000 --window 20261209T0800Z"
```

工具按批次号与窗口推出对象键与业务键，从 S3 取原文，用与作业**同一份代码**（`BatchAssembler`）重算根，再调 ledger 的 `GET /api/ledger/anchors/{key}/verification` 与链上比对。窗口也可写成 `2026-12-09T08:00:00Z`；窗口长度与作业不同时加 `--window-size PT1H`。

| 结果 | 退出码 | 含义 |
|---|---|---|
| `MATCH` | 0 | 原文与上链时一致 |
| `MISMATCH` | 1 | 任一条被改、删、加，或签名被换，或出现不属于该批次/窗口的行、无法解析的行（逐行列出 `problem:`） |
| `NOT_ANCHORED` | 2 | 链上没有这个批次窗口 |
| `OBJECT_MISSING` | 3 | 对象存储里没有原文 |
| — | 64 | 参数错误 |

只调换行的顺序仍是 `MATCH`：叶子顺序由读数本身决定，与文件行序无关，内容没有变。工具不验设备签名（需要设备公钥，属于 iot-ingest 的职责），但签名字节在叶子里，换签名同样报 `MISMATCH`。

### 5.1 经 API 校验（T602）

网页演示用 iot-ingest 的只读接口做同样的检查，不需要 JDK 21 与命令行：

```
GET /api/iot/batches/{batchId}/windows/{window}/verification     # window 写 20261209T0800Z
```

- 先在 ClickHouse 的窗口记录里找到这个窗口（找不到 404 `IOT.WINDOW_NOT_FOUND`），用记录的起止时间检查每行是否落在窗口内；再按第 3 节推出对象键与业务键，从 S3 取原文，按第 2 节规则重算根，调 ledger 比对。结果 200，`status` 与上表一致（`MATCH`、`MISMATCH`、`NOT_ANCHORED`、`OBJECT_MISSING`），并带 `recomputedRoot`、`onChainRoot`、`readings`、`problems`。
- 重算代码是 `services/iot-ingest/.../verify/BatchFile.java`、`MerkleTree.java`，与 flink-jobs 是两份实现（flink-jobs 是 JDK 21 独立构建，服务不能依赖它，ADR-0003）。两边用同一组固定向量钉住：`MerkleTreeTest` 的两个向量相同，`BatchFileTest` 的根由 Python 按本页规则独立算出；端到端由 P1 演示的真实 Flink 产物验证（见 `docs/tasks/T602.md`）。
- 唯一有意的差别：iot-ingest 用 Jackson 3，JSON 行末尾多余的内容按无效行处理（Jackson 2 会忽略），所以被追加过内容的文件在 API 上报 `MISMATCH`，只会更严，不会把被改过的文件判成 `MATCH`。
- 配置（都可选，缺了只有这个接口返回 503 `IOT.VERIFY_UNAVAILABLE`，接收读数不受影响）：`TRUSTSCF_IOT_VERIFY_LEDGER_URL`，以及与 flink-jobs 相同的 `S3_ENDPOINT`、`S3_REGION`、`S3_BUCKET`、`S3_ACCESS_KEY`、`S3_SECRET_KEY`。给 iot-ingest 的 S3 账号只开这个桶的读权限。

## 6. 测试与验证

| 测试 | 覆盖 |
|---|---|
| `MerkleTreeTest` | 固定测试向量（独立用 Python 计算）、域分隔、奇数上移、与 RFC 6962 递归定义对 1–100 个叶子逐一一致、空树拒绝 |
| `BatchAssemblerTest` | 与到达顺序无关、排序规则、重复与冲突重复、任一条变化改变根、叶子数据格式、聚合 |
| `TelemetryEnvelopeParserTest` | 以签名字节为准、超冷链范围的读数照样保留、eventId 不符、版本不符、各种畸形输入 |
| `BatchAnchorerTest` | 先存后上链、重放幂等、不覆盖不同原文、链上冲突、ledger 挂掉后重来只写一次 |
| `BatchVerifierTest` | **验收**：33 条读数逐条篡改都报 `MISMATCH`；换签名、删一条、加一条、坏行、跨批次/窗口的行；调换行序仍 `MATCH`；缺原文、未上链 |
| `HttpLedgerClientTest` | 200/202/409/4xx/5xx/连不上的映射、重试与放弃 |
| `PipelineMiniClusterTest` | 真实作业图在 MiniCluster（JDK 21）上跑：每个批次窗口一个根、与 `BatchAssembler` 一致、打乱顺序整体重放不重复写、不重复上链 |
| `IotBatchAnchorIT` | **验收**（Testcontainers：Kafka 4.3.2、ClickHouse 26.8、SeaweedFS 4.57）：3 个分区、按分区生成水位线（慢分区不会被快分区甩下）；90 条读数 + 1 条重投 + 1 条坏消息 → 1 个根上链、原文进 S3、聚合进 ClickHouse；换消费组无状态重放得到同一个根；迟到读数只进原始表；篡改 S3 中一条读数后校验报 `MISMATCH` |

`IotBatchAnchorIT` 默认用进程内的 ledger 替身（按 ledger README 的语义实现）。对真实 ledger 服务跑同一个测试：

```bash
make dev-run S=ledger &                                   # JDK 25：临时 MySQL + 内存账本，端口见日志
IT_LEDGER_URL=http://localhost:<端口> make test-integration-flink JAVA21_HOME=...
```


## 7. 运输结束关窗（T113）

设备在本批次最后一条正常读数中设置 `transportEnd: true`。这条读数保留温度等字段，按原有规则签名、去重并进入所属窗口的 Merkle 叶子。Flink 也把它作为结束信号送给与 `[ts − outOfOrderness, ts)` 重叠的更早窗口。结束信号副本不计入这些窗口的叶子或读数条数，仅有副本的窗口不上链。

一个窗口有真实读数，且其中出现过的设备都已送达结束信号时，窗口立即触发、生成批次并清空读数缓冲，`windowsClosedByTransportEnd` 加一。关闭标记保留至事件时间清理。此期间落在已关闭窗口内的新读数令 `readingsAfterTransportEnd` 加一，水位线清理窗口状态后到达的同窗口读数通过 `LATE` 侧输出令 `lateReadings` 加一。两个指标互不重复计数，这些读数都保留在 `iot_telemetry_raw`，窗口也不会再生成第二个批次。没有触发提前关窗的窗口按原有水位线规则处理。

若同一批次某台设备所在的 Kafka 分区严重滞后，其他设备全部结束时，窗口可能还没看到该设备的第一条读数，因而提前关闭。该设备随后到达的同窗口读数只留在原始表并计数。重放时若这些读数赶在关窗前到达，根可能改变，按第 4 节记 `OBJECT_CONFLICT`，保留已有原文和链上根。窗口纳入的真实读数集合相同时，设备之间的交错顺序不影响根。
