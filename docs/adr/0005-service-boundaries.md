# ADR-0005 P1 服务拆分、边界与通信方式

- 状态：已决定（待人评审 PR 后生效）
- 日期：2026-12-09
- 关联任务：T101（P1 拆分见 `docs/tasks/P1-plan.md`，用户 2026-12-09 已确认）

## 背景

- P1 要落地 US-1 IoT 存证、US-2 应收账款、US-3 对账和 LedgerService，T102–T108 会并行开工，需要先统一服务清单、边界、通信方式和每个服务的起步骨架，否则每个任务各搭一套。
- AGENTS.md 第 7 节要求“服务之间只通过 API 或消息通信，不跨服务直连对方数据库”，需要一个能被构建检查的落地方式，而不只是约定。
- dev-aws 只有 2 核 4 GB（见 `docs/environments.md`），P1 服务数要克制；调试先在云端临时容器做（用户 2026-12-09 决定，见 `docs/cloud-debugging.md`）。

## 备选方案

**1. 公共代码怎么组织**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：一个 `common` 大模块 | 简单 | 只要错误码的服务也被迫带上 Redis、JDBC，容易变成大杂烩 |
| B：按能力拆成小模块（选中） | 服务只引需要的能力；依赖方向清楚 | 模块多几个 POM |
| C：不共享，复制粘贴 | 服务完全独立 | 错误格式、日志脱敏、幂等实现会分叉 |

**2. 服务间同步调用**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：Spring `RestClient` + `@HttpExchange` 接口 + Nacos 服务发现（选中） | Spring Framework 自带，不新增依赖；声明式接口写法和 Feign 接近 | 熔断要另配（P1 后段按需加 Resilience4j，需另行批准） |
| B：Spring Cloud OpenFeign | 资料多 | 官方已进入维护模式，新增依赖 |
| C：gRPC | 性能好、强类型 | 新增工具链，P1 收益不明显 |

**3. 禁止跨服务直连数据库的落地方式**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：只写在文档里 | 零成本 | 无法检查 |
| B：每个服务独立库 + 独立账号 + 构建期依赖检查（选中） | 数据库权限挡住运行期越界，enforcer 挡住编译期越界 | 每加一个服务要建库建账号 |
| C：每个服务独立 MySQL 实例 | 隔离最彻底 | dev-aws 内存放不下 |

## 决策

### P1 服务清单与边界

| 服务 | 拥有的数据（只有它能写） | 对外提供 | 依赖谁 |
|---|---|---|---|
| gateway-edge（T108） | 限流计数（Redis） | 唯一公网入口、鉴权、限流、转发 | 下游服务的 HTTP API |
| iot-ingest（T103） | 设备状态缓存（Redis） | MQTT 接入、签名校验 | EMQX、Kafka |
| flink-jobs（T104，JDK 21） | ClickHouse 时序表 | 聚合、批次 Merkle Root | Kafka、ClickHouse |
| scf-core（T105、T106） | 库 `trustscf_scf_core`：订单、收货、应收账款、融资申请 | 业务 HTTP API；应收账款状态变更事件 | ledger（经本地 outbox + HTTP 受理接口，ADR-0006）；T106 视需要用 Redis |
| reconcile（T107） | 库 `trustscf_reconcile`：四类凭据版本、对账结果、差异清单 | 对账 HTTP API | ledger 的核验 API；P1 凭据由来源方经对账 API 推送，scf-core 的 API 与事件留到需要时再接（ADR-0013） |
| knowledge（T203，P2） | 库 `trustscf_knowledge`：文档版本、存证与索引状态；S3 桶 `trustscf-knowledge`：文档原文；Milvus 集合 `<env>_trustscf_kn_chunks_<维度>` 与 ES 索引 `<env>-trustscf-kn-chunks`：文档片（T204） | 文档导入、原文读取、存证核验、索引状态与切片 HTTP API（ADR-0015、ADR-0016） | ledger 的存证与核验 API；经 `ModelClient` 调向量模型 |
| ledger（T102） | 库 `trustscf_ledger`：本地消息表；链上数据 | LedgerService（ADR-002）的 HTTP 查询/核验 API；消费上链请求 | FISCO BCOS |

`services/demo-service` 是模板，不是业务服务，不部署到 dev-aws。

### 通信方式

- **同步（查询、需要立即结果的命令）**：HTTP/JSON。服务内用 `RestClient` + `@HttpExchange` 声明式接口，经 Nacos 服务发现；外部请求只从 gateway-edge 进入。错误一律是 common-web 的统一格式（RFC 9457 + `code` + `requestId`），调用方按 `code` 分支。
- **异步（状态变更、上链、可重放的事件）**：Kafka，至少一次投递，消费者必须幂等。主题命名 `trustscf.<领域>.<事件>`，例如 `trustscf.iot.telemetry`、`trustscf.scf.receivable-state-changed`、`trustscf.ledger.anchor-requested`；消息体带事件 id（作为幂等键）、业务键与发生时间。具体字段在 T102–T105 定，写进各自任务与架构文档。
- **上链**：业务服务不直接调链。scf-core、flink-jobs 发“上链请求”事件，ledger 消费后写链，失败由 ledger 的本地消息表重试（ADR-002）。
- **请求 id**：`X-Request-Id` 由 gateway-edge 生成或透传，各服务原样转发并写进日志（common-web 的 `RequestIdFilter`）。

### 公共模块（`services/common-*`）

| 模块 | 内容 | 依赖 |
|---|---|---|
| common-core | `ErrorCode`、`CommonErrorCode`、`BusinessException`；日志脱敏（`SensitiveDataMasker`）；结构化日志默认配置 | 只有 spring-boot |
| common-web | 统一错误响应 `GlobalExceptionHandler`、`RequestIdFilter`、Actuator 健康检查约定 | common-core、webmvc、actuator、validation |
| common-idempotency | `@Idempotent` 拦截器、`IdempotencyGuard`（Redis 快速路径）、`IdempotencyRecordRepository`（唯一索引兜底）、建表脚本 `db/common` | common-core、data-redis、jdbc |

公共模块只放横切能力，不放任何业务类型。新增公共能力先问：“是否至少两个服务需要、且与业务无关？”否则留在服务内。

### 幂等（双保险）

1. 快速路径：`@Idempotent` 拦截器用 `Idempotency-Key` 在 Redis 里两阶段占位（PROCESSING → DONE），并发重复直接 409，不进业务代码。
2. 兜底：业务方法在同一个数据库事务里调用 `IdempotencyRecordRepository.claim(scope, key)`，`idempotency_record(scope, idem_key)` 唯一索引保证 Redis 丢键（主从切换、过期）时也不会写第二次。
3. 消息消费者用 `IdempotencyGuard.begin/complete/abort`，键为事件 id。

并发控制（乐观锁、分布式锁）另见 ADR-006（T105）。

### 禁止跨服务直连数据库的落地

- 每个服务一个库（`trustscf_<服务>`）和一个只对该库有权限的 MySQL 账号，表结构只由该服务自己的 Flyway 迁移；CI 与开发共用实例时库名加后缀区分（AGENTS.md 5.1）。建库建账号在第一个用到 MySQL 的任务（T102）里补进 `deploy/`。
- 构建期：`services/pom.xml` 的 enforcer 规则 `service-boundaries` 只允许服务依赖 `common-*` 和其他服务的 `*-api` 模块（只含契约类型），依赖别的服务实现或 spike 直接构建失败。
- 需要别人的数据：调对方 API 或订阅对方事件，自己保存需要的副本。

### 健康检查约定（common-web 默认配置）

- 只暴露 `health`、`info`；不显示组件明细（`show-details=never`），避免泄露主机与版本。
- 开启探针：`/actuator/health/liveness`、`/actuator/health/readiness`，以及 `/livez`、`/readyz`。
- liveness 只反映进程本身；readiness 由服务在自己的 `application.yml` 里用 `management.endpoint.health.group.readiness.include` 列出硬依赖（如 `db`、`redis`），依赖不通时摘流量而不是重启。
- 日志默认输出 ECS 格式 JSON（带 `service.name`、`requestId`），所有字符串字段经脱敏；任何 profile 都不切回纯文本（纯文本会绕过脱敏），本地阅读用 `jq`。

## 后果

- 好处：每个服务以同样方式起步（父 POM + 按需引入 common 模块）；错误格式、日志、幂等、健康检查一致；越界依赖在构建期就失败。
- 代价：多了 3 个公共模块；每个服务要建自己的库与账号；Redis 与数据库各写一次幂等记录。`idempotency_record` 会持续增长，需要按 `created_at` 定期清理（列入 T105 或之后的运维任务）。
- 重新评估：服务数超过 dev-aws 承载、或 HTTP 调用链出现明显延迟问题时，重新评估合并服务或引入 gRPC；需要熔断时另开 ADR 引入 Resilience4j。

## 验证

- `make verify`：公共模块单测（错误格式、请求 id、脱敏、日志默认配置、幂等首次/重复/并发重复/过期/失败释放、自动装配）。
- `make test-integration`：幂等契约测试在真实 Redis 8.4 上重跑；唯一索引在 MySQL 8.4 上验证（含事务回滚释放）；demo-service 在真实 MySQL + Redis 上启动，健康检查 UP，Redis 丢键后唯一索引仍拦住重复请求。
- 2026-12-09 在云端临时容器（Docker 29.9.3、JDK 25.0.5）全部通过。
