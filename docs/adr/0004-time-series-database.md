# ADR-0004 IoT 时序库：ClickHouse 与 TimescaleDB

- 状态：待定（实测已完成；按事先写定的规则 5，结论由人决定，推荐见「决策」）
- 日期：2026-12-07（2026-12-08 回填实测）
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
- 不符合：预期 ClickHouse 在 Q2、Q5 全量聚合上领先，实测 TimescaleDB 压缩后反而快 1.6 到 2.3 倍；压缩后体积（215 MiB）也与 ClickHouse（190 MiB）接近。可能原因（未验证）：本实验为省内存把 ClickHouse 的 `max_threads` 限到 2 并关了未压缩缓存；`LowCardinality` 列上的 GROUP BY 与 `countIf` 在两线程下没有发挥优势；TimescaleDB 压缩后按 `batch_id, device_id` 分段，聚合只需扫少量列段。
- 注意：TimescaleDB 压缩后的数字代表“全部数据都已压缩”的理想状态。生产上最近一个 chunk（本设计为 1 天）仍是行存，混合查询会介于两列之间；ClickHouse 则写入即列存，没有这段窗口。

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
| 3 维持 ClickHouse | 部分满足：导入吞吐 9.6 倍（满足）；Q2、Q5 ClickHouse 为 301、462 ms，比 TimescaleDB 压缩后的 134、293 ms 更慢（不满足） |
| 4 改选 TimescaleDB | 不触发：ClickHouse 可用，规则 3 只有一项不满足，且 Q4 ClickHouse 更快（6 ms 对 9.4 ms） |
| 5 | 适用：交给人决定 |

### 推荐（待人确认）

推荐维持 ClickHouse。理由按对本项目的影响排序：

1. 内存：dev-aws 只有 4 GB，base 组预计占约 2.9 GB 上限。ClickHouse 导入与查询峰值为 347 MiB 与 181 MiB，TimescaleDB 为 804 MiB 与 818 MiB；在这台机器上只有 ClickHouse 有可能与 base 组同时运行。
2. 写入：Flink 本来就要攒批写入，这正是 ClickHouse 快 9.6 倍的场景；小批量写入的劣势可以通过攒批或 `async_insert` 消除。
3. 查询：五条查询两边都在 0.5 秒以内，对演示与风控场景都够用；TimescaleDB 压缩后在全量聚合上的优势是 1.6 到 2.3 倍，并且依赖压缩策略及时运行。
4. 存储与许可：压缩后体积接近；ClickHouse 为 Apache 2.0，不需要考虑 TSL。

选 TimescaleDB 的理由同样成立：标准 PostgreSQL 与 MyBatis-Plus 直接可用，学习成本低，全量聚合更快。如果更看重“少学一种 SQL 方言”，可以选它，代价是更高的内存占用与压缩策略的运维。

## 后果

- 选 ClickHouse：Flink sink 必须攒批，写入链路要处理“攒批与幂等”（同一批重复写入需要去重，可用 `ReplacingMergeTree` 或在 Flink 侧保证 exactly-once，留给 T007 与 P1）；查询服务要单独维护一套 ClickHouse SQL；小内存配置要随 T005 进入正式 compose。
- 选 TimescaleDB：可复用 PostgreSQL 生态与 MyBatis；需要配置压缩策略与保留策略，并接受 TSL 许可。
- 重新评估时机：P5 压测得到真实写入速率与数据量后；或远程主机规格变化（例如试用机 2027-03-07 到期迁移）时。

## 验证

- 数据生成：`tools/iot-datagen/gen_iot_readings.py`，单元测试 `python3 -m unittest discover -s tools/iot-datagen`。
- 实验工具：`spikes/tsdb-compare/bench.py`，单元测试 `python3 -m unittest discover -s spikes/tsdb-compare`。
- 实测：2026-12-08 在 dev-aws 按 `spikes/tsdb-compare/README.md` 第 3 节运行，结果在 `spikes/tsdb-compare/results/`。
- 实验过程中发现并修复：ClickHouse 26.8 在缩小后台线程池后，MergeTree 的 `number_of_free_entries_in_pool_*` 默认值（20、25）超过池大小（8），服务拒绝启动（错误码 36），已在 `clickhouse/config.d/low-memory.xml` 中调为 4。这一配置要随 T005 带入正式 compose。
- 未验证：ClickHouse 放开 `max_threads` 或加 projection 后 Q2、Q3、Q5 能否反超；可在 P5 压测时补测。
