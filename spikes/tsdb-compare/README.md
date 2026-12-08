# tsdb-compare：ClickHouse 与 TimescaleDB 对比实验（T008）

一次性验证工程，不得被 `services/` 依赖。结论见 `docs/adr/0004-time-series-database.md`。

## 1. 比什么

同一份合成数据（`tools/iot-datagen` 生成，默认 2000 台设备 × 每 30 秒一条 × 48 小时 = 1152 万行，约 940 MB CSV），在同样的 CPU 与内存上限下，依次单独启动一个引擎，测：

| 维度 | 指标 |
|---|---|
| 写入吞吐 | 单流批量导入（ClickHouse `INSERT ... FORMAT CSV`，TimescaleDB `COPY`）；小批量写入（200 条 INSERT，每条 1000 行，接近 Flink sink 的写法） |
| 聚合查询 | Q1 单批次按小时统计；Q2 全量超温计数 Top10；Q3 最近一小时每台设备最新值；Q4 单设备 6 小时明细；Q5 全量 5 分钟降采样。每条查询跑 1 次冷启动加 5 次热查询，报告热查询中位数，并记录结果行数做两边交叉核对 |
| 资源 | 空闲内存、导入峰值内存、查询峰值内存、磁盘占用；TimescaleDB 额外测压缩（columnstore）前后的体积与查询耗时 |
| 运维复杂度 | 定性对比，见 ADR-004 |

## 2. 文件

| 文件 | 作用 |
|---|---|
| `docker-compose.yml` | 两个引擎，按 profile 单独启动；镜像版本固定；不映射任何端口，只用 `docker exec` |
| `clickhouse/config.d/low-memory.xml`、`clickhouse/users.d/low-memory.xml` | 小内存配置：缩小缓存与后台线程，关闭不需要的系统日志表，关闭并行解析，大聚合落盘 |
| `clickhouse/schema.sql`、`timescale/schema.sql` | 表结构：ClickHouse 按天分区、`ORDER BY (batch_id, device_id, ts)`；TimescaleDB 按天切 chunk，加 `(batch_id, device_id, ts)` 与 `(device_id, ts)` 索引，压缩按设备分段 |
| `bench.py` | 实验运行器（只用 Python 标准库）：起容器、建表、导入、查询、采样内存、写结果 JSON，`report` 子命令生成对比表 |
| `test_bench.py` | 运行器中不依赖数据库的部分的单元测试 |
| `results/` | 每次运行的 JSON 与汇总 Markdown，文件名带环境标签 |

## 3. 怎么跑（在远程主机上，不在本机）

按 AGENTS.md 5.1，数据库只在远程环境启动。**SSH 到远程主机，在主机上的仓库副本里执行以下全部命令**：`bench.py` 在本机读取 CSV、生成批量 SQL，容器再从同一目录只读挂载，所以 Python、数据目录和 Docker 必须在同一台机器上。不要在本机用 `DOCKER_CONTEXT` 指向远端执行，那样容器看不到本机生成的文件。

dev-aws 上代理账号 trustscf 没有 Docker 权限（见 docs/environments.md 第 5 节），基准要用管理员账号 `ubuntu` 运行。

每次运行使用独立的 Compose 项目 `tsdb-<engine>-<variant>-<label>`，开始和结束时只清理本项目的容器与卷；`--keep` 保留的环境不会被其他标签或变体的运行清掉，同一引擎、变体、标签重跑会替换它。

结果有效性：导入后的实际行数必须等于 CSV 行数，吞吐按实际行数计算；不符时结果 JSON 写 `"valid": false` 和原因，命令以退出码 2 结束，`report` 拒绝任何无效或未跑完的样本。2026-12-08 之前生成的结果文件补写了 `"valid": true`：当时的运行器在行数不符时会写备注，这些文件都没有该备注。

```bash
# 1) 生成数据（约 35 秒，940 MB）
mkdir -p ~/tsdb-data
python3 tools/iot-datagen/gen_iot_readings.py --out ~/tsdb-data/readings.csv

# 2) 依次跑两个引擎（各约 10 到 20 分钟），一次只起一个
#    dev-aws（2 核 4G）：base 组在跑时先停掉，给容器 2g 上限（2026-12-08 的结果就是这样跑的）
#    只有 2G 的机器：上限改为 --mem 1500m，给系统留余量
python3 spikes/tsdb-compare/bench.py run --engine clickhouse --data-dir ~/tsdb-data --label aws-2c-2g --mem 2g
python3 spikes/tsdb-compare/bench.py run --engine timescale  --data-dir ~/tsdb-data --label aws-2c-2g --mem 2g

# 3) 生成对比表（按 clickhouse、timescale、timescale-compressed 的顺序列文件）
python3 spikes/tsdb-compare/bench.py report spikes/tsdb-compare/results/clickhouse-aws-2c-2g.json \
  spikes/tsdb-compare/results/timescale-aws-2c-2g.json spikes/tsdb-compare/results/timescale-compressed-aws-2c-2g.json \
  > spikes/tsdb-compare/results/aws-2c-2g.md
```

补测变体（见 `bench.py` 中的 `VARIANTS`）加 `--variant`，例如 `--engine clickhouse --variant lz4`、`--engine timescale --variant parallel`；结果文件名会带上变体名。

在按量开的更大机器上跑时，换一个 `--label`（例如 `aws-4c-8g`）并去掉 `--mem`，结果文件互不覆盖。

单元测试（不需要数据库）：

```bash
python3 -m unittest discover -s spikes/tsdb-compare
python3 -m unittest discover -s tools/iot-datagen
```

## 4. 公平性与已知偏差

- 两个引擎各自单独运行，资源上限相同；每次运行前 `down -v`，从空库开始。
- 查询耗时取引擎自己报告的时间（`clickhouse-client --time`、psql `\timing`），不含 `docker exec` 启动开销；批量导入取外部计时，含约 0.1 秒的 exec 开销，相对几十秒可忽略。
- 持久化语义不同：PostgreSQL 默认每次提交 fsync WAL；ClickHouse 默认写 part 不 fsync。小批量写入的差距有一部分来自这里，ADR 中单独说明。
- `clickhouse-client --time` 只精确到毫秒，所以 ClickHouse 的耗时是整数毫秒。
- ClickHouse 每次 INSERT 生成一个 part，小批量写入后依赖后台合并；生产上应攒批或开启 `async_insert`。本实验故意不开，以暴露这一特性。
- TimescaleDB 用社区版镜像（含 TSL 许可的压缩功能），`-oss` 镜像没有压缩。
- 冷启动查询未清操作系统页缓存，第一次查询只代表“刚导入后”的状态。
- 数据规模是 48 小时，远小于生产；结论只用于 P0 选型，P5 压测再按真实规模校准。
