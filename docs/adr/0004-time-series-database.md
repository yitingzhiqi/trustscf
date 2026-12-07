# ADR-0004 IoT 时序库：ClickHouse 与 TimescaleDB

- 状态：待定（实验工具已就绪，实测数据待在远程主机运行后回填，见「验证」）
- 日期：2026-12-07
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
- 远程环境目前只有一台阿里云 2 vCPU、2 GB 内存的试用机，常驻 MySQL、Redis、MinIO；时序库属于 data 组，按需启动，重负载时另开按量机器。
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

> 尚未运行。云端开发环境按 AGENTS.md 5.1 不启动数据库，需要在远程主机上执行 README 第 3 节的命令，再把 `results/<label>.md` 的数字填入下表。

| 指标 | ClickHouse | TimescaleDB 行存 | TimescaleDB 压缩后 |
|---|---|---|---|
| 空闲内存 | 待实测 | 待实测 | — |
| 单流批量导入（行/秒）与峰值内存 | 待实测 | 待实测 | — |
| 小批量写入 200 × 1000 行（行/秒） | 待实测 | 待实测 | — |
| 磁盘占用 | 待实测 | 待实测 | 待实测 |
| Q1 单批次小时统计（热中位数） | 待实测 | 待实测 | 待实测 |
| Q2 全量超温 Top10 | 待实测 | 待实测 | 待实测 |
| Q3 每设备最新值 | 待实测 | 待实测 | 待实测 |
| Q4 单设备 6 小时明细 | 待实测 | 待实测 | 待实测 |
| Q5 全量 5 分钟降采样 | 待实测 | 待实测 | 待实测 |
| 查询峰值内存 | 待实测 | 待实测 | 待实测 |

预期（来自公开资料与引擎原理，不是实测，回填后逐条核对）：ClickHouse 在磁盘占用、批量导入、Q2 与 Q5 这类全量聚合上领先；TimescaleDB 行存在 Q4 单设备明细上不弱于 ClickHouse；小批量写入 ClickHouse 会因为 part 过多而变慢或触发合并压力。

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

暂定维持 ClickHouse 作为默认时序库，待实测数据按下面的判定规则确认或推翻。规则在跑实验之前写定，避免看了数据再找理由：

1. 正确性前提：两边导入行数都等于 11,520,000，五条查询的结果行数一致；否则先修实验，不下结论。
2. 可运行性：在 1.5 GB 内存上限下，哪一方跑不完全部步骤（OOM 或查询被内存限制拒绝），记为在当前机器上不可用。
3. 维持 ClickHouse：批量导入吞吐不低于 TimescaleDB 的 2 倍，且 Q2、Q5 的热查询中位数不高于 TimescaleDB 压缩后的一半。
4. 改选 TimescaleDB：ClickHouse 在规则 2 中不可用，或规则 3 的两项都不满足且 Q4 明显更慢。
5. 其余情况（差距都在 2 倍以内）：交给人决定，取舍点是“性能余量”与“学习与运维成本、TSL 许可”。

## 后果

- 选 ClickHouse：Flink sink 必须攒批，写入链路要处理“攒批与幂等”（同一批重复写入需要去重，可用 `ReplacingMergeTree` 或在 Flink 侧保证 exactly-once，留给 T007 与 P1）；查询服务要单独维护一套 ClickHouse SQL；小内存配置要随 T005 进入正式 compose。
- 选 TimescaleDB：可复用 PostgreSQL 生态与 MyBatis；需要配置压缩策略与保留策略，并接受 TSL 许可。
- 重新评估时机：P5 压测得到真实写入速率与数据量后；或远程主机规格变化（例如试用机 2027-03-07 到期迁移）时。

## 验证

- 数据生成：`tools/iot-datagen/gen_iot_readings.py`，单元测试 `python3 -m unittest discover -s tools/iot-datagen`。
- 实验工具：`spikes/tsdb-compare/bench.py`，单元测试 `python3 -m unittest discover -s spikes/tsdb-compare`。
- 实测：在远程主机按 `spikes/tsdb-compare/README.md` 第 3 节运行，结果提交到 `spikes/tsdb-compare/results/`，并回填本文件「实测结果」表与状态。
