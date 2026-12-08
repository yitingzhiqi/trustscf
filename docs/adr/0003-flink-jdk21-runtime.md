# ADR-0003 Flink 运行时与 JDK 21/25 分离

- 状态：已决定（待人评审 PR 后生效）
- 日期：2026-12-07
- 关联任务：T007

## 背景

- 除 Flink 外所有服务用 JDK 25（ADR-001）；根 POM 的 enforcer 要求 JDK 25，并继承 Spring Boot 的依赖管理。
- Flink 官方 Docker 镜像目前只有 `java17`（默认）与 `java21` 两种变体，没有 JDK 25；产品简报已决定 Flink 用 JDK 21。
- Flink 作业以“胖 jar”提交到 Flink 集群，运行时类路径由 Flink 镜像决定，和 Spring Boot 服务完全不同。
- 远程主机 dev-aws 只有 2 核 4 GB，常驻组件约占 2.6 GB，Flink 只能按需起停。

## 备选方案

**1. 版本选择**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：Flink 2.2.1（选中） | 有 `2.2.1-java21` 官方镜像；Kafka 连接器 5.1.0-2.2、JDBC 连接器 4.1.0-2.2 都已发布，ClickHouse 写入有退路 | 不是最新小版本 |
| B：Flink 2.3.x | 最新 | Docker Hub 上暂只有 `2.3.0-java21`，2.3.1 镜像未出；JDBC 连接器还没有 2.3 版本 |
| C：Flink 1.20 LTS 线 | 资料多 | 1.x 已进入维护期，DataStream API 与 2.x 有破坏性差异，P1 还要再迁一次 |

**2. ClickHouse 写入**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：ClickHouse 官方连接器 0.3.0（选中） | 官方维护、异步批量写入、自带 HTTP 客户端（已 shade） | 官方文档写明在 Flink 2.0.x 上测试；只有 at-least-once；没有死信队列 |
| B：flink-connector-jdbc 4.1.0-2.2 + clickhouse-jdbc | Flink 官方连接器、资料多 | JDBC 逐批 `INSERT`，对 ClickHouse 不是推荐写法；多一个驱动依赖 |
| C：自己写 Sink | 完全可控 | 重试、背压、检查点状态都要自己做，不符合“只做最小链路” |

**3. JDK 21 与 JDK 25 的隔离方式**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：Flink 作业独立 Maven 构建（选中） | 不继承根 POM，自己的 enforcer 只接受 JDK 21；Spring Boot BOM 不会污染 Flink 类路径 | 两套构建，CI 要两个 JDK |
| B：根 reactor 里的子模块 + Maven Toolchains | 一条命令构建全部 | 根 POM 的 Boot 依赖管理会改写 Flink/Kafka 的传递依赖版本；toolchains 需要每台机器配 `toolchains.xml` |
| C：全部服务降到 JDK 21 | 一个 JDK | 违背 ADR-001，放弃 JDK 25 的虚拟线程改进等 |

## 决策

1. Flink **2.2.1**，运行镜像 `flink:2.2.1-java21`；Kafka 连接器 5.1.0-2.2；ClickHouse 写入用官方连接器 0.3.0。若远程集成测试证明官方连接器在 2.2.1 上有问题，退回方案 B（JDBC），不改作业结构。
2. 分离方式选 A：`spikes/flink-job/pom.xml`（P1 起 `flink-jobs/`）是独立 Maven 工程，**不在根 reactor 里**，enforcer 要求 `[21,22)`，并开启 `requireUpperBoundDeps`。
3. 统一入口：`make verify-flink` / `make test-integration-flink`，通过 `JAVA21_HOME` 选 JDK；`make verify` 不变（只用 JDK 25）。
4. 镜像：`deploy/flink/Dockerfile` 多阶段构建（Temurin 21 上的 Maven 打包 → Flink 镜像 application mode）；基础镜像版本写死，默认从 Docker Hub 拉取，拉不到时用构建参数换成镜像源。
5. 交付语义：至少一次 + ClickHouse `ReplacingMergeTree` 去重（排序键 `(device_id, event_id)`），满足“消费者必须幂等”。

## 后果

- 好处：两个运行时互不影响；Flink 作业的依赖冲突由自己的 enforcer 发现（已经发现 Kafka 连接器的 Jackson 2.22 与自选版本不一致并修正）。
- 代价：Jenkins 需要 JDK 21 与 JDK 25 两个构建环境（T009 用两个容器 agent 解决）；版本矩阵分成两处维护（根 POM 与 Flink POM）。
- 恢复（2026-12-08 实测，见 `deploy/flink/README.md`）：TaskManager 故障后从文件检查点恢复；整个集群停机再启动时没有 HA，作业以新 Job 启动，只从 Kafka 已提交偏移继续，不恢复算子状态。当前作业无状态，数据不丢不重（ReplacingMergeTree 去重）；P1 有状态作业需要 JobManager HA 或停机前做 savepoint。
- 风险：官方 ClickHouse 连接器只声明在 Flink 2.0.x 上测试（本项目已在 2.2.1 上实测通过）；`FINAL` 查询有开销，P1 聚合表改用物化视图。
- 重新评估：Flink 发布 JDK 25 镜像时；ClickHouse 连接器声明支持 2.2+ 时；Flink 2.3.x 镜像与 JDBC 连接器齐全时。

## 验证

| 验收标准（T007） | 状态 | 证据 |
|---|---|---|
| 最小作业消费 Kafka 并写入 ClickHouse | 完成 | 2026-12-08 在云端临时容器中运行 `make test-integration-flink`（JDK 21.0.13）：`KafkaToClickHouseIT` 通过，用时约 15 秒。Kafka 4.1.1 与 ClickHouse 25.8 由 Testcontainers 临时启动；102 条消息（100 条正常、1 条重复投递、1 条坏消息）经官方 ClickHouse 连接器 0.3.0 写入后，`FINAL` 计数恰好 100 条、5 台设备。说明官方连接器在 Flink 2.2.1 上可用。另外，镜像 `flink:2.2.1-java21` 内 JDK 为 21.0.13、作业 jar 位置与权限正确 |
| JDK 21 与 JDK 25 的运行时分离方案写入 ADR-003 | 完成 | 本文；反向验证：用 JDK 25 构建 Flink 工程被 enforcer 拒绝 |
