# ADR-0004 IoT 时序库：ClickHouse 与 TimescaleDB

- 状态：已决定（2026-12-08，人选择「ClickHouse + 默认 LZ4」）
- 日期：2026-12-07（2026-12-08 回填实测与补测）
- 关联任务：T008

## 背景

冷链设备经 EMQX、Kafka 进入 Flink，Flink 做窗口聚合与异常检测后写入时序库（见 `docs/01-architecture.md` 第 2 节）。时序库要支撑的访问：

| 访问 | 例子 | 对应实验查询 |
|---|---|---|
| 单批次统计 | 某批货在途每台设备每小时的均值、最低、最高温度，用于融资前风控 | Q1 |
| 全量告警统计 | 哪些批次超温（>8 ℃）次数最多 | Q2 |
| 设备最新状态 | 最近一小时每台设备的最新读数 | Q3 |
| 单设备明细 | 某设备 6 小时原始读数，用于争议核查 | Q4 |
| 大屏降采样 | 全部设备按 5 分钟聚合 | Q5 |

约束：

- 写入目标是峰值约 1 万条每秒（占位值，P0 压测后校准），由 Flink 攒批写入，不是逐条事务写。
- 时序数据只追加，不更新；需要按天清理过期数据。
- 远程开发主机为 AWS 美东 2 vCPU、4 GB（dev-aws），base 组中间件预计常驻约 2.9 GB 上限；时序库属于 data 组，按需启动，重负载时另开按量机器。
- 业务库已是 MySQL 8；不论选哪个，都要新增一种数据库。
- 团队技能是 Java 与 MySQL，学习成本要计入。

## 备选方案

| 方案 | 优点 | 缺点 |
|---|---|---|
| A. ClickHouse 26.8 LTS | 列式存储与按列编码，全量聚合与压缩比通常是强项；只追加、按分区删除的模型正好贴合 IoT；物化视图可做预聚合；Apache 2.0 许可；国内云有托管版可迁移（未核实具体规格） | SQL 方言与 MySQL 差异较大，不支持常规事务与高频更新；每次 INSERT 生成一个 part，必须攒批或开 `async_insert`；默认配置面向大内存机器，2 GB 环境要专门调小缓存与线程；JOIN 能力弱于关系库 |
| B. TimescaleDB 2.32（PostgreSQL 17 扩展） | 就是 PostgreSQL：标准 SQL、事务、JDBC 与 MyBatis 零门槛；行存加索引对单设备明细查询友好；hypertable 自动按时间分块，`drop_chunks` 清理；连续聚合可做预聚合；压缩（columnstore）后对聚合与体积有明显改善 | 压缩、连续聚合等功能在 Timescale License（TSL）下，不是 Apache 2.0（`-oss` 镜像不含）；行存未压缩时体积大、全量聚合慢；压缩是后台转换，刚写入的数据仍是行存；PostgreSQL 内存与 WAL 需按机器调参 |
| C. 不新增时序库，用 MySQL 分区表（未纳入实验） | 不增加组件 | 全量聚合与压缩明显弱，难以支撑 1 万条每秒持续写入后的分析查询；仅作对照，不展开 |

两边都用 Flink 写入：PostgreSQL 有 Flink JDBC connector 的官方方言；ClickHouse 可走 JDBC 驱动或专用 connector，具体在 T007 验证。

## 实测结果

实验方法、公平性说明见 `spikes/tsdb-compare/README.md`。数据：2000 台设备 × 每 30 秒 × 48 小时 = 1152 万行，脚本生成，固定随机种子。

环境：dev-aws（AWS 美东，2 vCPU、4 GB 宿主机），每个引擎单独运行，容器上限 2 vCPU、2 GB、无 swap；2026-12-08 运行，此时主机上没有其他容器。原始数据见 `spikes/tsdb-compare/results/*-aws-2c-2g.json` 与 `aws-2c-2g.md`。查询耗时为 5 次热查询的中位数，括号内为第一次。

| 指标 | ClickHouse 26.8.58.3 | TimescaleDB 2.32.2 行存 | TimescaleDB 压缩后 |
|---|---|---|---|
| 空闲内存 | 89 MiB | 88 MiB | — |
| 单流批量导入 | 14.5 s，79.3 万行/秒 | 139.1 s，8.3 万行/秒 | 压缩 2 个 chunk 用 28.1 s |
| 导入峰值内存 | 347 MiB | 804 MiB | — |
| 小批量写入 200 × 1000 行 | 1.6 万行/秒 | 4.5 万行/秒 | — |
| 磁盘占用 | 190 MiB | 2,851 MiB（含两个索引） | 215 MiB |
| Q1 单批次小时统计 | 16 ms（17） | 53.7 ms（204.4） | 18.6 ms（19.1） |
| Q2 全量超温 Top10 | 301 ms（348） | 1,622 ms（2,941） | 133.8 ms（133.5） |
| Q3 每设备最新值 | 193 ms（199） | 25.7 ms（55.5） | 127.4 ms（130.9） |
| Q4 单设备 6 小时明细 | 6 ms（11） | 8.1 ms（14.1） | 9.4 ms（10.8） |
| Q5 全量 5 分钟降采样 | 462 ms（454） | 1,484 ms（1,462） | 293.2 ms（334.7） |
| 查询峰值内存 | 181 MiB | 818 MiB | 613 MiB |

五条查询在三种情况下的结果行数一致（960、10、2000、720、576），导入行数都是 11,520,000。

与事前预期对照：

- 符合：ClickHouse 批量导入快约 9.6 倍、内存占用低 2 到 4 倍；小批量写入 ClickHouse 更慢（每次 INSERT 一个 part）；TimescaleDB 行存在单设备与“最新值”查询上有索引优势（Q3 最快）。
- 不符合：预期 ClickHouse 在 Q2、Q5 全量聚合上领先，实测 TimescaleDB 压缩后反而快 1.6 到 2.3 倍；压缩后体积（215 MiB）也与 ClickHouse（190 MiB）接近。当时猜测是线程上限所致，补测（下一节）否定了这一点：真正的原因是 ClickHouse 表上为省空间指定的 Gorilla/Delta+ZSTD 编码，在 2 核上解压成为瓶颈。
- 注意：TimescaleDB 压缩后的数字代表“全部数据都已压缩”的理想状态。生产上最近一个 chunk（本设计为 1 天）仍是行存，混合查询会介于两列之间；ClickHouse 则写入即列存，没有这段窗口。

## 补测：放开线程与其他调整（2026-12-08）

按人的要求先放开 ClickHouse 线程限制再补测。每个变体只比基线多改一处，以便单独读出每处改动的效果；TimescaleDB 也补测了放开并行度，保持公平。环境与上一节相同，第二轮基线重跑与第一轮相差在 ±5% 内，两轮可直接对比。原始数据：`spikes/tsdb-compare/results/aws-2c-2g-variants.md` 与对应 JSON。

| 变体 | 改了什么 |
|---|---|
| ClickHouse threads | 去掉 `max_threads=2` 与单查询内存上限，由引擎自选（实际仍取 2，因为容器只有 2 个 vCPU） |
| ClickHouse threads4 | 强制 4 线程（超过 CPU 数） |
| ClickHouse lz4 | 在 threads 基础上去掉列编码，用默认 LZ4 |
| ClickHouse lz4-skipidx | 在 lz4 基础上给 `ts` 加 minmax 跳数索引 |
| TimescaleDB parallel | `max_parallel_workers_per_gather` 由 1 改为 2 |

| 指标 | CH 基线 | CH threads | CH threads4 | CH lz4 | CH lz4-skipidx | TS parallel 行存 | TS parallel 压缩后 |
|---|---|---|---|---|---|---|---|
| 批量导入（行/秒） | 79.3 万 | 78.0 万 | 78.9 万 | 87.6 万 | 87.6 万 | 8.3 万 | — |
| 磁盘 | 190 MiB | 190 MiB | 190 MiB | 262 MiB | 262 MiB | 2,851 MiB | 215 MiB |
| Q1 | 17 ms | 17 ms | 16 ms | 14 ms | 14 ms | 53.7 ms | 18.5 ms |
| Q2 | 294 ms | 296 ms | 298 ms | 164 ms | 166 ms | 1,689 ms | 139.8 ms |
| Q3 | 185 ms | 178 ms | 189 ms | 89 ms | 86 ms | 25.3 ms | 126.3 ms |
| Q4 | 6 ms | 6 ms | 6 ms | 5 ms | 8 ms | 7.7 ms | 9.1 ms |
| Q5 | 476 ms | 474 ms | 462 ms | 269 ms | 267 ms | 1,492 ms | 301.9 ms |
| 查询峰值内存 | 148 MiB | 153 MiB | 154 MiB | 158 MiB | 158 MiB | 965 MiB | 666 MiB |

各变体的区别：

- 放开线程（threads、threads4）：没有效果，差异都在正常波动内。2 个 vCPU 上引擎自选的线程数本来就是 2，强制 4 线程只会让两个核来回切换。结论：线程不需要单独设置，保持默认。
- 换默认 LZ4 编码（lz4）：这是真正起作用的一处。全量聚合 Q2、Q5 快约 45%，Q3 快一半，导入快约 10%；代价是磁盘多 38%（190 到 262 MiB）。原因：Gorilla、Delta 加 ZSTD 压得更小，但解压更耗 CPU，在 2 核机器上瓶颈是 CPU 解压，不是磁盘读取。
- 加时间跳数索引（lz4-skipidx）：几乎没有收益，Q4 反而从 5 ms 变成 8 ms。原因是按天分区已经把时间范围裁剪掉了大半，剩下的索引判断反而是额外开销。结论：不加。
- TimescaleDB 放开并行度（parallel）：热查询基本不变（Q2 略慢约 4%），冷查询明显变慢（Q1 首次 204 到 674 ms，Q2 首次 2.9 到 5.4 秒），查询峰值内存 818 到 965 MiB。2 核上并行的协调开销超过收益。结论：保持 1。

补测后两边的最佳配置对比（ClickHouse lz4 对 TimescaleDB 并行度 1、全部压缩）：

| | ClickHouse lz4 | TimescaleDB 压缩后 | 谁占优 |
|---|---|---|---|
| 批量导入 | 87.6 万行/秒 | 8.3 万行/秒（压缩另需约 28 秒） | ClickHouse，约 10 倍 |
| 小批量写入 | 1.6 万行/秒 | 4.5 万行/秒 | TimescaleDB，约 2.8 倍 |
| 磁盘 | 262 MiB | 215 MiB（未压缩的当天 chunk 另算） | 接近 |
| Q1 / Q4 | 14 / 5 ms | 18.6 / 9.4 ms | ClickHouse 略优 |
| Q2 / Q5 全量聚合 | 164 / 269 ms | 134 / 293 ms | 基本持平 |
| Q3 每设备最新值 | 89 ms | 127 ms（行存 25.7 ms） | 看数据是否已压缩 |
| 导入 / 查询峰值内存 | 326 / 158 MiB | 804 / 613 MiB | ClickHouse，约 1/2 到 1/4 |

## 运维复杂度对比

| 维度 | ClickHouse | TimescaleDB |
|---|---|---|
| 部署 | 单容器；小内存需要两份覆盖配置（本实验 `clickhouse/config.d`、`users.d`） | 单容器；镜像内置 `timescaledb-tune`，但必须显式传入内存与 CPU，否则按宿主机调参 |
| 写入方式 | 必须攒批（建议每批数千到数万行）或开 `async_insert` | 逐条或批量都可，批量更好 |
| 数据保留 | `ALTER TABLE ... DROP PARTITION` 或表级 TTL | `drop_chunks` 或保留策略 |
| 预聚合 | 物化视图、projection | 连续聚合 |
| 备份 | 内置 `BACKUP` 命令或 clickhouse-backup | pg_dump、pgBackRest 等成熟工具 |
| Java 接入 | 官方 clickhouse-java（JDBC 与 client-v2）；MyBatis 可用但方言差异大 | 标准 PostgreSQL JDBC；MyBatis-Plus 直接可用 |
| 监控 | system 表丰富；本实验为省内存关闭了大部分系统日志表 | pg_stat_* 与 Timescale 信息视图 |
| 许可 | Apache 2.0 | 核心 Apache 2.0；压缩、连续聚合为 TSL（自用免费，不得作为数据库服务对外售卖） |
| 学习成本 | 新方言、MergeTree 排序键与分区设计 | 低，PostgreSQL 与 MySQL 概念接近 |

## 决策

### 事先写定的判定规则（2026-12-07，跑实验之前）

1. 正确性前提：两边导入行数都等于 11,520,000，五条查询的结果行数一致；否则先修实验，不下结论。
2. 可运行性：在内存上限下，哪一方跑不完全部步骤（OOM 或查询被内存限制拒绝），记为在当前机器上不可用。
3. 维持 ClickHouse：批量导入吞吐不低于 TimescaleDB 的 2 倍，且 Q2、Q5 的热查询中位数不高于 TimescaleDB 压缩后的一半。
4. 改选 TimescaleDB：ClickHouse 在规则 2 中不可用，或规则 3 的两项都不满足且 Q4 明显更慢。
5. 其余情况（差距都在 2 倍以内）：交给人决定，取舍点是“性能余量”与“学习与运维成本、TSL 许可”。

规则写定时的远程机器是 2 GB 的阿里云试用机，故规则 2 写的是 1.5 GB 上限；换到 4 GB 的 dev-aws 后实际用了 2 GB 上限，其余规则不变。

### 按规则判定

| 规则 | 结果 |
|---|---|
| 1 正确性 | 通过：行数与五条查询结果行数一致 |
| 2 可运行性 | 两边都在 2 GB 内跑完，无 OOM |
| 3 维持 ClickHouse | 部分满足：导入吞吐 9.6 倍（满足）；Q2、Q5 ClickHouse 为 301、462 ms，比 TimescaleDB 压缩后的 134、293 ms 更慢（不满足）。补测换 LZ4 后为 164、269 ms，与 TimescaleDB 基本持平，仍不到“一半”，判定不变 |
| 4 改选 TimescaleDB | 不触发：ClickHouse 可用，规则 3 只有一项不满足，且 Q4 ClickHouse 更快（6 ms 对 9.4 ms） |
| 5 | 适用：交给人决定 |

### 结论

2026-12-08 人确认采用推荐方案。维持 ClickHouse，并采用 lz4 配置：列不指定编码，用默认 LZ4；线程保持默认；不加时间跳数索引；保留小内存服务端配置。理由按对本项目的影响排序：

1. 内存：dev-aws 只有 4 GB，base 组上限约 2.6 GB，FISCO 节点约 0.5 GB。ClickHouse 导入与查询峰值为 326 MiB 与 158 MiB，TimescaleDB 为 804 MiB 与 613 MiB（行存查询 818 MiB）。在这台机器上，只有 ClickHouse 有可能与其他组件同时运行。
2. 写入：Flink 本来就会攒批写入，这正是 ClickHouse 快约 10 倍的场景；小批量写入慢的问题可以靠攒批或 `async_insert` 解决。
3. 查询：补测后全量聚合与 TimescaleDB 压缩后基本持平，单批次与单设备查询略优；而且不依赖压缩任务按时运行，刚写入的数据也是列存。
4. 存储与许可：磁盘多出约 20%（262 对 215 MiB）可以接受；ClickHouse 是 Apache 2.0，不需要考虑 TSL。

什么情况下改选 TimescaleDB：写入以高频小批量为主（快约 2.8 倍），且“每台设备最新值”这类走索引的点查是主要访问（行存 25.7 ms 对 89 ms）；或者更看重少学一种 SQL 方言、直接用 PostgreSQL 与 MyBatis-Plus。代价是内存占用高 2 到 4 倍，要维护压缩策略，并接受 TSL 许可。若选它，并行度保持 1，必须开压缩。

## 后果

已决定：ClickHouse 26.8 LTS，列使用默认 LZ4 编码，线程默认，不加时间跳数索引，保留小内存服务端配置（含 merge_tree 线程池阈值修复）。


- 选 ClickHouse：正式表结构用默认 LZ4（实验中的 `schema.sql` 保留 ZSTD 版本作为基线，不改）；Flink sink 必须攒批，写入链路要处理“攒批与幂等”（同一批重复写入需要去重，可用 `ReplacingMergeTree` 或在 Flink 侧保证 exactly-once，留给 T007 与 P1）；查询服务要单独维护一套 ClickHouse SQL；小内存配置要随 T005 进入正式 compose。
- 选 TimescaleDB：可复用 PostgreSQL 生态与 MyBatis；需要配置压缩策略与保留策略，并接受 TSL 许可。
- 重新评估时机：P5 压测得到真实写入速率与数据量后；或远程主机规格变化（例如试用机 2027-03-07 到期迁移）时。

## 验证

- 数据生成：`tools/iot-datagen/gen_iot_readings.py`，单元测试 `python3 -m unittest discover -s tools/iot-datagen`。
- 实验工具：`spikes/tsdb-compare/bench.py`，单元测试 `python3 -m unittest discover -s spikes/tsdb-compare`。
- 实测：2026-12-08 在 dev-aws 按 `spikes/tsdb-compare/README.md` 第 3 节运行，结果在 `spikes/tsdb-compare/results/`。
- 实验过程中发现并修复：ClickHouse 26.8 在缩小后台线程池后，MergeTree 的 `number_of_free_entries_in_pool_*` 默认值（20、25）超过池大小（8），服务拒绝启动（错误码 36），已在 `clickhouse/config.d/low-memory.xml` 中调为 4。这一配置要随 T005 带入正式 compose。
- 补测：2026-12-08 同一环境下跑了 5 个变体（见「补测」一节），放开线程无效，换 LZ4 编码有效。
- 未验证：ClickHouse 用 projection 或物化视图优化 Q3（每设备最新值）的效果；导入时开启并行解析（`input_format_parallel_parsing`）对吞吐与内存的影响。可在 P5 压测时补测。
