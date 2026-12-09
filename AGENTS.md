# AGENTS.md

本文件是给 AI 编码代理（Claude Code、Codex）的入口说明。人类读者请先看 README.md。

## 1. 项目一句话

TrustSCF：可信供应链金融智能平台。Java 微服务 + AI 应用（RAG、Agent、LLM 网关）+ 联盟链存证，用于求职作品集。
演示故事：一批冷链水果从发货到融资结清的完整过程。

## 2. 开工前必读（按顺序）

1. `docs/00-overview.md`：目标、范围、非目标
2. `docs/01-architecture.md`：服务边界、数据流、契约草案
3. 当前任务文件 `docs/tasks/Txxx.md`：本次要做什么、验收标准
4. 相关 ADR（`docs/adr/`）：已做出的决策，不要推翻
5. `docs/workflow.md`：协作流程

## 3. 技术栈与版本

版本已由 ADR-001（`docs/adr/0001-build-tool-and-version-matrix.md`）确定，统一在根 `pom.xml` 管理。不要自行升级、降级或更换框架；要改先改 ADR。

| 领域 | 选择 |
|---|---|
| JDK | JDK 25（LTS）：除 flink-jobs 外所有服务；JDK 21：flink-jobs（见 ADR-003） |
| 构建 | Maven 3.9.11（经 `./mvnw`） |
| 框架 | Spring Boot 4.0.10、Spring Cloud 2025.1.5、Spring Cloud Alibaba 2025.1.0.0（Nacos 3.1.1 注册与配置）、Spring AI 2.0.3 |
| 持久层 | MyBatis-Plus 3.5.19（boot4 starter）、Flyway（Boot 管理），MySQL 8.4 LTS（业务库） |
| 缓存与锁 | Redis |
| 消息与流处理 | EMQX（MQTT）、Kafka、Flink |
| 向量与检索 | Milvus（向量）、Elasticsearch（关键词检索） |
| 时序 | ClickHouse |
| 对象存储 | SeaweedFS（S3 兼容；代码只用标准 S3 API。原定 MinIO，镜像已下架，见 T005） |
| 区块链 | FISCO BCOS、Solidity，经 LedgerService 抽象访问 |
| 测试 | JUnit 5、Testcontainers、k6（压测） |
| 交付 | Docker、Docker Compose（远程主机）、Jenkins、Kubernetes（远程 k3s）、Helm |

## 4. 目录结构

```
services/        各微服务（gateway-edge、iot-ingest、scf-core、reconcile、ledger、knowledge、risk-agent、llm-gateway）
                 与公共模块 common-core / common-web / common-idempotency、模板 demo-service（ADR-005）
flink-jobs/      流处理作业（JDK 21）
contracts/       Solidity 合约与合约接口说明
spikes/          一次性验证工程（兼容性、对比实验），不得被 services 依赖
deploy/          compose、helm、k8s、jenkins 配置
tools/           数据生成脚本、压测脚本、辅助工具
docs/            概览、架构、ADR、任务、流程、压测报告
```

## 5. 常用命令

统一入口为 `make`（需要 PATH 上是 JDK 25；Maven 由 `./mvnw` 自动下载）。不要自己发明命令，新增目标先改 `Makefile` 再更新本节。

| 命令 | 作用 | 状态 |
|---|---|---|
| `make help` | 列出所有目标 | 已落地（T003） |
| `make verify` | 编译（`-Xlint:all -Werror`）、单元测试、enforcer 静态检查；不启动容器、不连远程依赖（每个任务提交前必须通过） | 已落地（T003） |
| `make test-integration` | 单元测试 + 集成测试（`*IT`，用 Testcontainers，在远程环境或 CI 运行，不在本机跑） | 已落地（T003） |
| `make dev-run S=<服务>` | 安装该服务及公共模块后用 Testcontainers 临时依赖启动服务（`spring-boot:test-run`），只在云端会话或远程主机运行，见 `docs/cloud-debugging.md` | T101 落地 |
| `make device-sim` | 运行设备模拟器（`ARGS="--devices 20 --interval 1s"`），向 EMQX 发签名的合成遥测，见 `tools/device-sim/README.md` | T103 落地 |
| `make verify-flink` | Flink 作业（JDK 21，独立 Maven 构建）：编译、MiniCluster 单测、enforcer；`JAVA21_HOME` 指向 JDK 21 | T007 落地 |
| `make test-integration-flink` | Flink 作业 + Kafka/ClickHouse 集成测试（Testcontainers，远程或 CI） | T007 落地 |
| `make clean` | 清理构建产物 | 已落地（T003） |
| `make up-base` / `make up-data` / `make down` / `make ps` / `make logs` / `make backup` | 启停远程依赖（分组）。在 dev-aws 上由 `sudo trustscf-deps <目标>` 调用，见 `docs/environments.md` | 已落地（T005） |

## 5.1 运行环境（重要）

- 所有中间件与数据库（MySQL、Redis、Kafka、EMQX、Nacos、Milvus、Elasticsearch、ClickHouse、SeaweedFS、Flink、区块链节点、Jenkins、Kubernetes）都部署在远程环境，不得在本机启动。
- 本机只运行：IDE、代理、被开发服务本身（调试时连接远程依赖）和单元测试。合并后由 Jenkins 流水线部署到远程。
- 连接信息来自 `.env`（不提交），仓库只提交 `.env.example`。远程主机通过 `docker context` 或 SSH 隧道访问，细节见 `docs/environments.md`（T014 产出）。
- 依赖端口不得对公网开放，只经 VPN、SSH 隧道或安全组白名单访问。
- 代理只使用开发环境的最小权限账号，不使用 root 或管理员凭据，不接触其他环境。
- 不在日志、PR 描述、提示词、终端输出中打印连接密码、令牌或私钥。
- 集成测试（Testcontainers 临时起依赖、测完即删）可以在远程主机、CI 或云端临时容器（如 Claude Code 云端会话）中运行，不在个人电脑上运行；压测发起端放在远程环境，压测结果不受本机带宽影响。长期运行的组件只放远程主机。（2026-12-08 用户决定）
- 开发与 CI 共用同一套依赖时，用独立的库名、主题前缀、索引前缀区分，避免互相污染。

## 6. 工作方式

1. 一次只做一个任务，范围以任务文件为准，超出范围的发现记录在 PR 描述里，不要顺手改。
2. 开始编码前先给出实现计划（涉及哪些文件、测试怎么写、风险点），等人确认后再动手。
3. 分支名：`feature/T003-version-matrix`；提交信息用英文 Conventional Commits，例如 `feat(scf-core): add receivable state machine`。
4. 小步提交，每个提交都能编译。
5. 通过 PR 合并，不直接推送 main。PR 按 `.github/pull_request_template.md` 填写。

## 7. 编码约定

- 语言：代码、注释、提交信息、API 文档用英文；`docs/` 与任务文件用中文。
- 分层：controller、service、repository；服务之间只通过 API 或消息通信，不跨服务直连对方数据库。
- 幂等：所有外部入口与消息消费者必须幂等，使用幂等键，并有测试。
- 链上数据：只存哈希、状态与关键事件，原文放对象存储（SeaweedFS，S3 API）。
- 配置：来自环境变量与 Nacos，不写死；密钥只放 `.env`，仓库只提交 `.env.example`。
- 日志：结构化日志；不得打印密钥、个人信息、含敏感内容的完整提示词。
- 模型调用：业务代码通过 `ModelClient` 抽象调用，不直接依赖某家模型 SDK（P4 切换到 llm-gateway）。

## 8. 禁止事项

- 不引入未经任务或 ADR 批准的新依赖；确需引入时，在 PR 中说明理由与替代方案。
- 不修改 LedgerService 接口、合约接口、对外 API 契约，除非任务明确要求，并同步更新文档。
- 不提交密钥、令牌、`.env`、真实数据。
- 不在本机启动 MySQL、Redis、Kafka 等依赖服务（见 5.1），不把依赖端口暴露到公网。
- 不使用任何前雇主的代码、数据或内部文档；所有数据为合成数据，由 `tools/` 脚本生成。
- 不通过删除或弱化测试让构建通过；不为让测试通过而 mock 掉本该验证的真实依赖。
- 不在高风险操作（放款、状态不可逆变更）中让 Agent 绕过人工确认。
- 不直接推送 main，不改写已合并的历史。

## 9. 完成定义

一个任务只有同时满足以下条件才算完成：

- [ ] 任务文件中的验收标准全部满足，并在 PR 中逐条说明如何验证
- [ ] `make verify` 通过，CI 通过
- [ ] 新增或更新了测试，覆盖正常路径、边界与失败路径
- [ ] 相关文档已同步（架构文档、ADR、任务文件状态）
- [ ] 做出了取舍就写 ADR，发现了风险就列在 PR 描述中
- [ ] PR 中包含「给学习者的说明」：关键类与流程、设计取舍、三个可能被面试官追问的问题

## 10. 不确定时怎么办

- 需求或契约不清楚：停下来，列出选项与各自影响，等人决定，不要猜。
- 依赖或版本不兼容：记录现象、版本号与复现步骤，写入 PR 描述，不要用临时方案悄悄绕过。
- 发现任务文件本身有误：指出问题并建议修改，不要默默偏离。

## 11. 双工具分工

- Claude Code：实现、重构、编写单元测试与集成测试。
- Codex：独立评审与补测。只依据 `docs/` 与任务文件的验收标准评审，不依赖实现者的对话；补充边界、异常与安全用例；检查实现是否偏离验收标准。
- 评审意见分「必须修改」与「建议」两级。
