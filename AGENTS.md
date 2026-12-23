# AGENTS.md

本文件是给 AI 编码代理（Claude Code、Codex）的入口说明。人类读者请先看 README.md。

## 1. 项目一句话

TrustSCF：可信供应链金融智能平台。Java 微服务 + AI 应用（RAG、Agent、LLM 网关）+ 联盟链存证，用于求职作品集。
演示故事：一批冷链水果从发货到融资结清的完整过程。

## 2. 开工前必读（按顺序）

1. `docs/00-overview.md`：目标、范围、非目标
2. `docs/01-architecture.md`：服务边界、数据流、契约草案
3. 当前任务：GitHub Issue（标签 `task`，由规划者按 `.github/ISSUE_TEMPLATE/task.md` 写）或任务文件 `docs/tasks/Txxx.md`：本次要做什么、验收标准
4. `agent-roles.yml`：当前谁规划、谁开发、谁评审（第 11 节）
5. 相关 ADR（`docs/adr/`）：已做出的决策，不要推翻
6. `docs/workflow.md`：协作流程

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
| 前端（演示页） | Vue 3 + Vite + TypeScript + Element Plus，Node 26 LTS、npm（`web/`，见 ADR-0031） |
| 测试 | JUnit 5、Testcontainers、k6（压测）；前端 Vitest |
| 交付 | Docker、Docker Compose（远程主机）、Jenkins、Kubernetes（远程 k3s）、Helm |

## 4. 目录结构

```
services/        各微服务（gateway-edge、iot-ingest、scf-core、reconcile、ledger、knowledge（T203 起）、risk-agent、llm-gateway、mcp-server（只读 MCP 接口，ADR-0050））
                 与公共模块 common-core / common-web / common-idempotency / common-ai（ModelClient，ADR-0014）/ common-apidoc（只在测试里生成 OpenAPI，ADR-0037）/ common-tracing（调用链，ADR-0038）、模板 demo-service（ADR-005）
flink-jobs/      流处理作业（JDK 21）
web/             浏览器演示页（Vue 3，独立 npm 构建，T601 起，ADR-0031）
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
| `make coverage` / `make coverage-badge` | 与 `make verify` 相同的检查加 JaCoCo，汇总 `services/` 的单元测试覆盖率（不含集成测试），报告在 `tools/coverage/target/site/jacoco-aggregate`；`coverage-badge` 用上次结果重新输出模块表和徽章。只报告不设门槛，见 ADR-0032 | T609 落地 |
| `make api-docs` | 从各服务控制器重新生成 `docs/api/*.json`（OpenAPI，不起容器）；改了对外接口后运行并提交，否则 `make verify` 会失败，见 `docs/api/README.md` | T613 落地 |
| `make test-integration` | 单元测试 + 集成测试（`*IT`，用 Testcontainers，在远程环境或 CI 运行，不在本机跑） | 已落地（T003） |
| `make dev-run`（`S=<服务>`） | 安装该服务及公共模块后用 Testcontainers 临时依赖启动服务（`spring-boot:test-run`），只在云端会话或远程主机运行，见 `docs/cloud-debugging.md` | T101 落地 |
| `make device-sim` | 运行设备模拟器（`ARGS="--devices 20 --interval 1s"`），向 EMQX 发签名的合成遥测，见 `tools/device-sim/README.md` | T103 落地 |
| `make recon-datagen` | 生成四类对账凭据合成数据：先经 ledger 存证原件，再注入差异并提交到 reconcile（`ARGS="--orders 12 --run"`），见 `tools/recon-datagen/README.md` | T107 落地 |
| `make doc-datagen` | 生成合成的中文合同、制度文档与事实清单（`manifest.json`，供 T207 出评测题），加 `--knowledge-url` 时导入 knowledge（原文进 S3、哈希经 ledger 存证）（`ARGS="--contracts 2 --revise 1 --knowledge-url http://localhost:8083"`），见 `tools/doc-datagen/README.md` | T203 落地 |
| `make demo-p1` / `make demo-p1-down` | P1 端到端演示：一次性起依赖与服务，跑完设备上报→Merkle 上链→应收确权→融资放款→结清→四方对账，含两处篡改校验，结束即删（`KEEP=1` 保留，`demo-p1-down` 清理）；云端会话或 ≥5 GB 空闲的远程主机，需 `JAVA21_HOME`，`CHAIN=fisco` 走临时真链，见 `docs/demo/p1.md` | T109 落地 |
| `make demo-p2` / `make demo-p2-down` | P2 端到端演示：一次性起 MySQL、SeaweedFS、ES、Milvus 与 ledger、knowledge，导入合成合同与制度（哈希上链），演示带引用的问答、冲突并列作答、拒答、检索调试输出，再篡改一份原文验证答案不再采用它；结束即删（`KEEP=1` 保留，`demo-p2-down` 清理）；云端会话或约 3 GB 空闲的远程主机，需 `TRUSTSCF_DASHSCOPE_API_KEY`，`CHAIN=fisco` 走临时真链，见 `docs/demo/p2.md` | T208 落地 |
| `make demo-p3` / `make demo-p3-down` | P3 端到端演示：一次性起 P1、P2 的全部依赖与六个服务（含 risk-agent），两批读数（一批超温）上链、导入合同制度与一份埋有注入指令的制度，Agent 评估三笔融资、资金方确认后才审批，演示越权与过期建议被拒、注入被识别、改过的运行记录核验失败；结束即删（`KEEP=1` 保留，`demo-p3-down` 清理）；云端会话或约 10 GB 空闲的远程主机，需 `JAVA21_HOME` 与 `TRUSTSCF_DASHSCOPE_API_KEY`，`CHAIN=fisco` 走临时真链，见 `docs/demo/p3.md` | T307 落地 |
| `make demo-p4` / `make demo-p4-down` | P4 网关端到端演示：云端会话临时启动 Redis、MySQL 和网关，使用真实千问验证转发、降级、熔断、限流、缓存、脱敏、计费和 ModelClient 切换；JDK 25、Docker Compose、curl、jq、`TRUSTSCF_DASHSCOPE_API_KEY`，OpenAI Key 可选；见 `docs/demo/p4.md` | T408 落地 |
| `make obs-drill` / `make obs-down` | T502 上游故障演练，使用假上游，跑完清理容器、卷和网络（`KEEP=1` 保留）。在云端临时会话或远程主机运行，约需 7 GB 内存，见 `docs/observability/drill-T502.md` | T502 落地 |
| `make trace-demo` | 调用链演示：假上游，两次 Agent 请求穿过 gateway-edge、risk-agent、llm-gateway（第二次千问失败、降级到 DeepSeek），在 Jaeger 里核对；`KEEP=1` 保留并在 `127.0.0.1:55018` 查看，用 `make obs-down` 清理。云端临时会话或远程主机，约 3 GB 内存，见 `docs/observability/tracing.md` | T614 落地 |
| `make demo-key-rotation` | 不停机更换模型 Key 演示：假上游、现场生成的假 Key、一个真实网关进程，持续请求下换 Key 并吊销旧 Key，要求全部 200、进程不重启；不需要 Docker 和真实 Key，见 `docs/key-rotation.md` | T619 落地 |
| `make demo-env` / `make demo-env-check` / `make demo-env-verify-clean` | 串行运行、检查并清理 P1–P4 演示，生成报告。健康检查与清理核对可单独运行，见 `docs/demo/env.md` | T503 落地 |
| `make web-build` | 演示前端（`web/`，Node 26）：`npm ci`、ESLint、vue-tsc 类型检查、Vitest 单测、`vite build` 产出 `web/dist`；不需要 JDK，也不在 `make verify` 里 | T601 落地 |
| `make web-static` | 静态演示版网页（T607）：同 `web-build` 的检查后 `vite build --mode static` 产出 `web/dist-static`，回放录制的真实接口返回，不连后端、不调模型，任何静态托管都能打开；并把 `docs/api` 做成可浏览的接口文档页 `api-docs/`（T613）；重新录制见 `docs/demo/web.md` | T607 落地 |
| `make web-dev` | 启动演示前端开发服务器（:5173），把 `/api`、`/auth` 代理到 `TRUSTSCF_GATEWAY_URL`（默认 `http://localhost:8080`）的 gateway-edge；登录要网关开 `GATEWAY_DEMO_LOGIN_ENABLED=true`，只在一次性环境开，见 `web/README.md` | T601 落地 |
| `make demo-web` / `make demo-web-smoke` / `make demo-web-down` | 网页演示环境：一条命令起 demo-p3 的依赖与服务（不跑 P3 故事）、运维令牌、gateway-edge（演示登录，:38086）与构建好的网页（`vite preview`，`127.0.0.1:4173`），保留运行；`demo-web-smoke` 用 Playwright 在浏览器里走完整条故事（真实千问），`demo-web-down` 清理；不能与 demo-p3 同时开；云端会话或约 10 GB 空闲的远程主机，需 demo-p3 的全部条件加 Node 26，见 `docs/demo/web.md` | T605 落地 |
| `make verify-flink` | Flink 作业（`flink-jobs/`，JDK 21，独立 Maven 构建）：编译、MiniCluster 单测、enforcer；`JAVA21_HOME` 指向 JDK 21；T007 spike 用 `FLINK_POM=spikes/flink-job/pom.xml` | 已落地（T007） |
| `make test-integration-flink` | Flink 作业 + Kafka/ClickHouse/SeaweedFS 集成测试（Testcontainers，远程或 CI） | 已落地（T007；T104 起指向 `flink-jobs/`） |
| `make iot-batch-verify` | 校验一个 IoT 批次窗口：从 S3 取原文重算 Merkle Root 与链上比对（`ARGS="--batch <批次> --window 20261209T0800Z"`），见 `docs/iot/merkle-batches.md` | T104 落地 |
| `make dependency-scan` | OWASP Dependency-Check（两套构建），CVSS ≥ 7 失败；有环境变量 `NVD_API_KEY` 时走 NVD API，没有时读 NVD 公开数据文件，首次下载要几分钟 | 已落地（T009；免 Key T609） |
| `make k8s-lint` | 用每个服务的 values 检查并渲染 Helm chart（`deploy/helm/trustscf-service`），需 Helm 4，不需要集群 | T010 落地 |
| `make service-image`（`S=<服务> TAG=<标签>`） | 在 Docker 主机把已构建的服务 jar 打成 `trustscf/<服务>:<标签>` 镜像 | T010 落地 |
| `make k8s-deps` / `make k8s-deploy`（`S=<服务> TAG=<标签>`） / `make k8s-smoke` / `make k8s-down` | 在当前 kubectl 指向的 k3s 上：建命名空间 `trustscf-dev`、随机密钥与 MySQL/Redis/Kafka；用 Helm 部署一个服务并冒烟，失败回滚；经网关走一笔订单到存证；**删除整个命名空间**。只对远程 k3s 或云端临时集群执行，见 `docs/k8s-deploy.md` | T010 落地 |
| `make clean` | 清理构建产物 | 已落地（T003） |
| `make up-base` / `make up-data` / `make up-search` / `make down` | 启停远程依赖（分组），作用于远程主机；`up-search` 只起 ES 与 Milvus（常驻 dev-kamatera），要求 `.env` 有 `MILVUS_ROOT_PASSWORD` | 已落地（T005；`up-search` T202） |
| `make env` / `make ps` / `make logs` / `make deps-config` / `make backup` / `make mysql-accounts` / `make clickhouse-accounts` | 生成 `.env`、查看状态与日志、校验 compose、备份数据、补建每服务 MySQL 账号（T102）、补建 ClickHouse 只读账号 `iot_query_ro`（T307）；同样只在远程主机执行 | 已落地（T005） |
| `make perf-jar` | 构建被测服务的 jar（需 JDK 25） | T012 落地 |
| `make perf-image` | 在 Docker 主机把 jar 打成 `trustscf/vm-web:perf` 镜像 | T012 落地 |
| `make perf-baseline` | 在远程 Docker 主机跑 k6 基线压测，参数见 `tools/perf/README.md` | T012 落地 |
| `make perf-pc2` / `make perf-pc2-down` | 按场景跑 PC-2 压测与清理（`S=s1\|s2\|s3\|s4\|all`），只在远程 Docker 主机或临时云端测试环境运行，见 `tools/perf/README.md` | T501 落地 |
| `make rag-eval` | 文档问答评测（T207）：从 doc-datagen 的 `manifest.json` 出题（≥50 题），调 knowledge 的检索与问答，按规则判分；默认数据另加 30 道手写难题（`--set base\|hard\|all`）；加 `--judge openai` 才调另一家模型当裁判（`ARGS="--manifest target/doc-datagen/manifest.json --judge openai"`），见 `tools/rag-eval/README.md` | T207 落地 |
| `make index-status` / `make index-rebuild` / `make index-rollback` / `make index-drop` | knowledge 检索索引的查看、按当前切片规则与设置重建并切换（`ARGS="--no-switch"` 只建不切）、回滚、删除备用索引；`KNOWLEDGE_URL` 默认 `http://localhost:8083`，经网关时设 `TRUSTSCF_OPERATOR_TOKEN`；重建会把全部文档重新向量化，需要 curl、jq，见 `docs/knowledge/index-rebuild.md` | T617 落地 |
| `make agent-eval` | 风控 Agent 评测（T306）：用合成夹具跑融资、问答、权限边界与注入任务，默认用千问按规则判分，可比较模型并启用跨厂商裁判，见 `services/risk-agent/README.md` | T306 落地 |
| `make mcp-eval` | 评测模型能否自己选对 MCP 工具（T627）：60 道题，真实的 mcp-server 加合成数据，按规则判分；默认千问跑一次，可设 `MODELS=qwen,deepseek`、`REPEAT=5`、`TASKS=HARD,S01`、`OUT=<目录>`。会调真实模型并花 token（两家各 5 次约 290 万输入），见 `services/mcp-server/README.md` | T627 落地 |
| `make ai-probe` | 测本机到百炼、Anthropic 的连通性与延迟，有 Key 时再测真实小调用（`ARGS="--rounds 5 --env-file .env"`），只需 bash 与 curl，见 `tools/ai-probe/README.md` | T201 落地 |

在远程主机上，代理账号 `trustscf` 不直接执行这些 make 目标，而是经 `sudo trustscf-deps <命令>` 调用（白名单脚本，只运行 main 上已合并的配置，见 `docs/environments.md` 第 5 节）。新增目标后同步更新本表，`tools/docs/check-agent-docs.sh` 会检查 Makefile 里的每个目标都在本节出现。

## 5.1 运行环境（重要）

- 所有中间件与数据库（MySQL、Redis、Kafka、EMQX、Nacos、Milvus、Elasticsearch、ClickHouse、SeaweedFS、Flink、区块链节点、Jenkins、Kubernetes）都部署在远程环境，不得在本机启动。
- 本机只运行：IDE、代理、被开发服务本身（调试时连接远程依赖）和单元测试。合并后由 Jenkins 流水线部署到远程。
- 连接信息来自 `.env`（不提交），仓库只提交 `.env.example`。远程主机通过 `docker context` 或 SSH 隧道访问，细节见 `docs/environments.md`（T014 产出）。
- 依赖端口不得对公网开放，只经 VPN、SSH 隧道或安全组白名单访问。
- 代理只使用开发环境的最小权限账号，不使用 root 或管理员凭据，不接触其他环境。代理账号不在 docker 组，操作依赖只经 `sudo trustscf-deps`；需要管理员账号的操作由人确认后执行。
- 不在日志、PR 描述、提示词、终端输出中打印连接密码、令牌或私钥。
- 集成测试（Testcontainers 临时起依赖、测完即删）可以在远程主机、CI 或云端临时容器（如 Claude Code 云端会话、Codex 云端环境）中运行，不在个人电脑上运行；压测发起端放在远程环境，压测结果不受本机带宽影响。长期运行的组件只放远程主机。（2026-12-08 用户决定）
- 开发与 CI 共用同一套依赖时，用独立的库名、主题前缀、索引前缀区分，避免互相污染。

## 6. 工作方式

1. 一次只做一个任务，范围以任务文件为准，超出范围的发现记录在 PR 描述里，不要顺手改。
2. 开始编码前先给出实现计划（涉及哪些文件、测试怎么写、风险点）。人已授权的任务（与其他进行中的任务不改同一批文件、不争用同一台远程主机的内存）可直接开工，计划写进 PR 描述；需要取舍时先停下来问（先讲清各选项的区别，再给推荐）。
3. 分支名：`feature/T003-version-matrix`；提交信息用英文 Conventional Commits，例如 `feat(scf-core): add receivable state machine`。
4. 小步提交，每个提交都能编译。
5. 通过 PR 合并，不直接推送 main。PR 按 `.github/pull_request_template.md` 填写，直接开正式 PR（不开草稿）；依赖未合并的分支时，把 PR 叠在那个分支上，并在描述里写明。

## 7. 编码约定

- 语言：代码、注释、提交信息、API 文档用英文；`docs/` 与任务文件用中文。
- 分层：controller、service、repository；服务之间只通过 API 或消息通信，不跨服务直连对方数据库。
- 幂等：所有外部入口与消息消费者必须幂等，使用幂等键，并有测试。
- 链上数据：只存哈希、状态与关键事件，原文放对象存储（SeaweedFS，S3 API）。
- 配置：来自环境变量与 Nacos，不写死；密钥只放 `.env`，仓库只提交 `.env.example`。
- 日志：结构化日志；不得打印密钥、个人信息、含敏感内容的完整提示词。
- 模型调用：业务代码通过 `ModelClient` 抽象调用（`services/common-ai`，ADR-0014），不直接依赖某家模型 SDK 或 Spring AI 类型（P4 切换到 llm-gateway）；唯一例外是声明 Agent 工具用的 `@Tool`、`@ToolParam` 注解，工具调用走 `ModelClient.chatWithTools`（ADR-0008）。mcp-server 不调模型，用 Spring AI 的 MCP 服务端模块，工具一律只读（ADR-0050）。模型 Key 只用 `TRUSTSCF_DASHSCOPE_API_KEY`、`TRUSTSCF_ANTHROPIC_API_KEY`、`TRUSTSCF_OPENAI_API_KEY`（T207 裁判与 T306 Agent 对比用）、`TRUSTSCF_DEEPSEEK_API_KEY`（T306 Agent 对比用）环境变量；llm-gateway 另可从 `TRUSTSCF_LLM_GATEWAY_KEY_DIRECTORY` 下的同名文件读取，用于不停机换 Key（ADR-0043）。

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

## 11. 角色与分工（按 `agent-roles.yml`）

谁做什么不写死在这里：开工前先读根目录的 `agent-roles.yml`，按自己的工具名（`claude-code` 或 `codex`）找到自己的角色，只做该角色的事。切换分工只改那个文件（走 PR）。

| 角色 | 做什么 | 不做什么 |
|---|---|---|
| 规划者（`planner`） | 把需求拆成任务，每个任务写一个 GitHub Issue（模板 `.github/ISSUE_TEMPLATE/task.md`）：目标、改动范围、已定方案（接口、数据流、异常处理）、禁止事项、验收标准、完成定义；回答开发者在 Issue 里的提问；需要人拍板的先问人 | 不写实现代码，不跑长测试，不反复通读整个仓库 |
| 开发者（`developer`） | 领一个 Issue，按 Issue 实现；跑 `make verify` 和 Issue 要求的集成测试，自己修失败；开正式 PR，描述按 `.github/pull_request_template.md` 写（含测试报告与「给学习者的说明」）；按评审意见修改 | 不改任务范围，不做架构或契约决策，不合并、不推 main；Issue 没写清的先在 Issue 里提问并停下，不自己发挥 |
| 评审者（`reviewer`） | 只看 PR 的 diff 和测试报告，对照 Issue 验收标准与第 12 节评审，留行内意见、总评论和评审标签 | 不改实现代码；`reviewer_adds_tests: false` 时不写补测，缺的测试在评论里写明由开发者补 |
| 合并者（`merger`） | 满足 `docs/workflow.md` 2.5 的条件后合并 | 不绕过评审合并 |

开发者的两条硬规则：

- **最多修 `max_fix_rounds` 轮**（当前 2 轮）：测试失败或评审意见，每推一次修改算一轮；用完还不过，停下来，在 PR 描述的「卡点」一节写清卡在哪（现象、命令与输出摘要、已试过什么、怀疑的原因），不要硬干，等规划者或人回复。
- **Issue 没写清就先问**：在 Issue 里评论问题（列出可选做法与各自影响），停下等规划者回答；不要猜。

任何角色都要遵守第 8 节；开发者不删改评审者或补测者写的断言（认为断言有误时在 PR 里说明理由，由人决定）。评审意见写在 GitHub PR 的行内评论里，开头标 `[阻塞]`、`[建议]` 或 `[小问题]`，含问题、影响与建议改法；PR 用标签 `review:阻塞` / `review:建议` / `review:通过` 标出结论。完整流程见 `docs/workflow.md`。

## 12. Code Review Rules（Review guidelines）

评审者（见 `agent-roles.yml`）评审时按本节执行，开发者开 PR 前自查也按本节执行。Codex 在 GitHub 上自动评审或被 `@codex review` 唤起时同样读取本节；Codex 不是当前评审者时，它的自动评审只作参考，结论以评审者为准。

### 评审范围

- 只评审本 PR 这一层的改动。叠加 PR 只看相对 base 分支的 diff，不重复评下层 PR 已有的问题。
- 依据只有 `docs/`、Issue 或任务文件的验收标准、ADR 和本文件，不依赖实现者的对话。
- 逐条对照 Issue 或任务文件的验收标准；没满足或没给验证方式的，至少标 `[建议]`。
- 新提交推上来后只复审新改动，以及与已解决评论有关的部分；已解决的评论不重复提。

### 评论格式

- 行内评论开头标级别：
  - `[阻塞]`：错误、安全问题、违反第 8 节禁止事项、验收标准未满足，合并前必须改。
  - `[建议]`：应该改，但不阻止合并。
  - `[小问题]`：措辞、命名、格式。
- 每条评论都要写明问题、影响、建议改法。需要补测时按第 11 节开补测 PR，并在评论里链接它。
- 每个 PR 一条总评论：分别列出阻塞、建议、小问题的条数，并给出结论。
- 按最严重的一条打标签，三个标签互斥：有阻塞打 `review:阻塞`，只有建议打 `review:建议`，否则打 `review:通过`。复审后更新标签。

### 必查项

- 密钥、令牌、连接密码、私钥是否出现在代码、日志、PR 描述或测试数据里。
- 外部入口与消息消费者是否幂等，是否有对应测试。
- 是否引入了未经批准的依赖，是否擅改 LedgerService、合约或对外 API 契约（第 8 节）。
- 是否通过删除或弱化测试、mock 掉真实依赖让构建通过。

### 权限边界

评审者只评审（`reviewer_adds_tests: true` 时另可补测：只推 `test/*` 分支、只改测试代码与测试数据，如 `src/test/`、`*_test.*`、`*-test.sh`），不改实现代码、不推送其他分支、不批准；合并只由合并者在 2.5 的条件满足后进行。
