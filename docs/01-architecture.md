# 架构说明（草案，随 ADR 演进）

## 1. 服务清单

| 服务 | 职责 | 主要技术 | 数据存储 | 阶段 |
|---|---|---|---|---|
| gateway-edge | 对外入口、鉴权、限流 | Spring Cloud Gateway | Redis | P1 |
| iot-ingest | MQTT 接入、设备签名校验、写入 Kafka、WebSocket 推送 | Spring Boot | Redis（设备状态） | P1 |
| flink-jobs | 窗口聚合、异常检测、Merkle 批次生成 | Flink（JDK 21） | Kafka、ClickHouse | P1 |
| scf-core | 订单、收货、应收账款、融资申请与状态机 | Spring Boot、MyBatis-Plus | MySQL | P1 |
| reconcile | 四方对账、差异清单 | Spring Boot | MySQL | P1 |
| ledger | LedgerService 实现，链交互，本地消息表重试补偿 | FISCO BCOS Java SDK | MySQL（消息表）、链 | P1 |
| knowledge | 文档导入、切片、向量化、混合检索、问答 | Spring AI | MySQL（文档版本与存证状态，T203）、Milvus、Elasticsearch、SeaweedFS（S3） | P2 |
| risk-agent | 风控 Agent、工具调用、人工确认、审计（工具调用与权限见 ADR-0008） | Spring AI（经 common-ai） | MySQL（T303 起：待确认建议；T304 加审计） | P3 |
| llm-gateway | 多模型路由、对话与重排降级（ADR-0047）、对话流式转发（ADR-0046）、OpenAI 对话经 Responses API、熔断（Resilience4j）、按调用方限流与日配额（Redis）、精确匹配响应缓存（Redis）与默认关闭的语义缓存（ADR-0049），出网前脱敏（ADR-0027、ADR-0044、ADR-0048）、回答还原、用量与计费（MySQL） | Spring MVC（RestClient） | Redis、MySQL | P4 |
| mcp-server | 只读 MCP 接口：Claude 等客户端以登录者身份查询订单、应收、批次温度、对账、文档与链上记录（ADR-0050，见 [mcp.md](mcp.md)） | Spring MVC、Spring AI MCP Server | 无 | T626 |

P1 服务的边界、各自拥有的数据、同步/异步通信方式见 ADR-005（`docs/adr/0005-service-boundaries.md`）。每个服务以 `services/pom.xml` 为父工程，按需引入公共模块：`common-core`（错误码、日志脱敏）、`common-web`（统一错误响应、请求 id、健康检查约定）、`common-idempotency`（幂等键：Redis + 唯一索引）。`services/demo-service` 是起步模板。

P2、P3 阶段业务服务通过 `ModelClient` 抽象调用模型，P4 可设 `TRUSTSCF_AI_GATEWAY_ENABLED=true` 和 `TRUSTSCF_AI_GATEWAY_URL`（网关根地址）切到 llm-gateway。调用方默认取 `spring.application.name`，可用 `TRUSTSCF_AI_GATEWAY_CALLER_ID` 覆盖。 网关的厂商 Key 可以不重启更换，见 [key-rotation.md](key-rotation.md)（ADR-0043）。

## 2. 主数据流

```mermaid
flowchart LR
  D[设备模拟器] -->|MQTT QoS 1| E[EMQX]
  E --> I[iot-ingest]
  I --> K[(Kafka)]
  K --> F[flink-jobs]
  F --> C[(ClickHouse)]
  F -->|Merkle Root| L[ledger]
  S[scf-core] -->|状态变更、凭据存证| L
  L --> B[(FISCO BCOS)]
  S -->|业务事件| K
  K -->|订单事件| R[reconcile]
  KN[knowledge] -->|文档哈希| L
  A[risk-agent] -->|只读工具| S
  A -->|核验存证| L
  A -->|对账结果| R
  A -->|制度问答| KN
  A -->|批次温度| I
  A -->|资金方确认后，以确认人身份审批| S
  A --> RM[(MySQL 待确认建议)]
  I -->|窗口查询（只读账号）| C
  A --> LG[llm-gateway]
  M[mcp-server] -->|以登录者身份只读查询| S & R & KN & I & L
  KN --> LG
```

## 3. 数据存储分工

| 存储 | 用途 |
|---|---|
| MySQL | 业务数据、本地消息表 |
| Milvus | 文档向量 |
| Elasticsearch | 文档与台账的关键词检索，与向量结果混合召回 |
| ClickHouse | IoT 时序与聚合数据 |
| Redis | 分布式锁、幂等键、设备状态缓存、限流计数 |
| SeaweedFS（S3） | 文档原文、IoT 原始批次文件 |
| FISCO BCOS | 哈希、状态、关键事件 |

## 4. LedgerService（见 ADR-0002）

```java
public interface LedgerService {
    /** Anchor a hash for a business key; idempotent by business key and hash. */
    AnchorReceipt anchorHash(AnchorRequest request);

    /** Verify that the given hash matches the one recorded on chain. */
    VerifyResult verifyHash(BusinessKey businessKey, Digest hash);

    /** Record a receivable state transition as a compare-and-set on the expected state, idempotent by request id; rejects illegal transitions and request id reuse. */
    TxReceipt recordStateChange(StateChangeRequest request);

    /** Return the full on-chain history for a business key. */
    List<LedgerEvent> queryHistory(BusinessKey businessKey);
}
```

业务服务只依赖该接口，不感知底层链。FISCO BCOS 为首个实现，Besu 为可选适配。业务键不得含个人信息；写操作全部幂等，暂时故障抛 `LedgerUnavailableException` 由本地消息表重试。合约见 `contracts/ledger/`。契约类型在 `services/ledger-api`（调用方只依赖它），实现、本地消息表与契约测试在 `services/ledger`，HTTP 接口见 `services/ledger/README.md`（T102）。各服务的完整接口说明见 [`docs/api`](api/README.md)，由控制器代码生成（T613）。

## 5. 关键机制

- 幂等：外部入口使用幂等键（`Idempotency-Key` 头 + `@Idempotent`）；Redis 两阶段占位挡并发重复，业务事务内的 `idempotency_record` 唯一索引兜底（ADR-005）。
- IoT 接入：设备用 Ed25519 对 MQTT 负载签名（MQTT 5 用户属性 `sig`），iot-ingest 验签后按 `deviceId:seq` 去重、写 Kafka 成功后才 PUBACK；Kafka 消息带原始负载与签名，下游可复核并按 `eventId` 去重。主题与格式见 `docs/iot/telemetry-messages.md`，取舍见 ADR-0011。
- 错误与日志：所有服务返回统一错误格式（RFC 9457 + `code` + `requestId`）；日志为 ECS JSON，带 `requestId`，字符串字段统一脱敏（ADR-005）。
- 文档存证（T203，ADR-0015）：knowledge 把文档原文按内容寻址存进 S3（`documents/<文档>/<SHA-256>`），版本登记在自己的库里，SHA-256 经 ledger 存证（业务键 `DOC:<文档>:v<版本>`）；同一文档同样字节再导入是重放，内容变了就是下一版本。核验时从 S3 读回原文重算哈希再与链上比对，不信任库里记录的哈希。
- 文档切片与索引（T204，ADR-0016）：每个版本导入后由后台任务处理（版本行兼做 outbox，租约认领、指数退避），流程如下：
  - 从 S3 读回原文，先核对哈希，不符就记为 FAILED。
  - 按 Markdown 标题分节切片（默认 500 字、重叠 80 字）。
  - 经 `ModelClient` 向量化后写入两处：Milvus（`<env>_trustscf_kn_chunks_<维度>`，HNSW + COSINE）和 ES（`<env>-trustscf-kn-chunks`，`cjk` 分析器）。
  - 片 id 为 `<文档>:v<版本>:<序号>`，重跑只会覆盖。
  - 只有每个文档的最新版本可以被检索，新版本建好后删除旧版本的片。
  - 可选的备用向量模型（T624，ADR-0047）：每片另存一份备用厂商的向量，放在单独的集合。一家停用时照常发布，恢复后补齐。
- 索引重建（T617，ADR-0041）：改了切片规则或设置后，在旧索引旁边建新一代，补齐后在库里一次切换 Milvus 与 ES；旧一代继续写入，可随时回滚。接口 `/api/knowledge/ops/index`，须 `OPERATOR` 角色，命令 `make index-rebuild`，见 `docs/knowledge/index-rebuild.md`。
- 混合检索（T205，ADR-0007）：`POST /api/knowledge/search`。问题向量化后查 Milvus，同时 ES 做 BM25，各取前 30，应用层 RRF（k=60）融合；按库里 INDEXED 版本号过滤残留旧片；前 20 个经 `ModelClient.rerank`（千问 `qwen3-rerank`）重排后返回 topK，每段带文档、版本、章节、原文偏移量与内容哈希。向量或重排失败时降级并在响应里写明；配了备用向量模型时改查备用集合，千问重排失败时由网关让对话模型打分（ADR-0047）。ES 故障返回 503。
- 文档问答（T206，ADR-0018）：`POST /api/knowledge/answer`。检索前 8 段；无片段或最高重排分低于 0.3 直接拒答；对涉及的文档版本从 S3 读原文重算哈希、经 ledger 与链上比对，并核对片段原文与偏移，被改过或原文丢失的剔除并警告，未上链的照用并标注；再由 `ModelClient.chat`（千问）仅依据片段作答，句末 `[n]` 引用；只有一部分有依据时答这部分并说明缺什么（T623）；模型拒答或答案无合法引用时拒答。ledger、S3、ES 或模型故障返回 503。`POST /api/knowledge/answer/stream`（T622，ADR-0046）用 SSE 边写边返回同一答案，第一处合法引用之前不发文字。
- 问答评测（T207）：`tools/rag-eval`（`make rag-eval`）从 doc-datagen 的事实清单出题，调检索与问答接口，按规则判分；加参数时由另一家模型（OpenAI，经 `ModelClient`）当裁判。结果见 `docs/eval/`。
- 服务边界：每个服务独立库与独立账号；构建期 enforcer 禁止服务依赖其他服务实现（ADR-005）。
- 最终一致：链上写入不与数据库事务强绑定，采用本地消息表加重试与补偿。
- 并发安全：同一笔应收账款、订单的状态变更用乐观锁（`version` 列，MyBatis-Plus 插件）；跨行不变量（T106 融资额度）优先用条件更新，分布式锁只在无法写成条件更新时用，且要有数据库兜底（ADR-0006）。
- scf-core 命令幂等：`Idempotency-Key` 头即 request id，`command_log` 主键与业务更新同事务提交，重放返回原结果；应收账款状态变更写本地 `ledger_outbox`，后台任务在事务外投递 ledger 受理接口，requestId 为 `scf-core-outbox-<行 id>`，ledger 不可用或进程退出后都能补链（ADR-0006，接口见 `services/scf-core/README.md`）。被拒绝或重试用尽的消息由带 `OPERATOR` 角色的运维经 `/api/scf/ops/outbox`、`/api/ledger/ops/messages` 重放或丢弃，操作留记录并有告警（T615，ADR-0039）。网页「后台管理」页（T621，ADR-0045）把这两类失败消息与 llm-gateway 的用量、缓存报表放在一起；网关只放行 `GET /api/llm-gateway/ops/**`，模型接口 `/v1/**` 仍只在内网。
- 业务事件（T111）：scf-core 把订单与应收的每次变化写进本地 `event_outbox`，与业务同事务，后台发到 Kafka `<env>.trustscf.scf.order-events`（键 = 订单号）与 `<env>.trustscf.scf.receivable-state-changed`（键 = 应收号），同键有序、至少一次。订单可带 `batchNo`（= IoT 批次 = 对账批次）；带批次号的订单，scf-core 作为来源方在同一事务里为订单、收货凭据写存证，reconcile 订阅订单事件生成同一份凭据（事件契约与映射在 `services/scf-core-api`，ADR-0013 补充）。发票、付款仍由卖方、资金方推送。
- 融资（T106）：在 `/api/scf/receivables/{id}/financings` 下申请、审批、准备放款及结清。一个应收账款可关联多笔融资，共用 MySQL 条件更新控制的额度。运营人员核对待放款记录后，从内网提交限时确认，确认路径在 `/api/scf/internal/**` 下，需要运营专用凭据。放款和结清经 outbox 存证到 `FIN-<id>:DISBURSED` 与 `FIN-<id>:SETTLED`，原文保留在 scf-core，账本保存 SHA-256。应收账款的 `RCV-<id>` 键记录聚合状态（ADR-0006）。
- 网关（ADR-0010）：gateway-edge 用 Spring Cloud Gateway（WebFlux）验证 HS256 JWT（`iss`、`aud`、`exp`、`sub`），`sub` 为调用方 id；按“调用方 × 上游服务”在 Redis 令牌桶限流，超限 429，Redis 故障时放行；转发前删除 `Authorization`、`Cookie`，写入 `X-Caller-Id` 与（令牌带 `roles` 时）`X-Caller-Roles`；`/api/*/internal/**` 不对外。各服务按这两个头自己做授权：scf-core 要求“角色 + 单据上的当事方 id”都对上，资金方可审批放款，风控 Agent 只读（T112，见 `services/scf-core/README.md`）。
- 降级：网关与核心链路配置限流、熔断、降级；LLM 上游故障时可切换模型或返回降级结果。
- Agent 安全：工具白名单；高风险操作必须人工确认；工具调用幂等且全程审计；对文档内容做提示词注入防护。
- MCP（T626，ADR-0050）：外部 MCP 客户端经 gateway-edge 的 `/api/mcp` 进来，网关验 JWT 后写入调用方头；mcp-server 没有自己的身份，把这两个头原样转给下游，看不看得到由各服务判断。只有 11 个只读工具，不调模型。
- 风控 Agent 审计（T304，ADR-0008）：risk-agent 在 MySQL 记录问答、融资评估和工具步骤，工具结果仅保留哈希和长度。问答按资金方和幂等键去重，失败或租约到期可重跑。完成行兼作 outbox，后台线程通过 ledger 提交规范摘要的 SHA-256。资金方可查自己的运行，并从库内记录重算摘要与链上哈希核对。risk-agent 另有定时任务，每小时把全部运行与链上比对，出报告并告警（T618，ADR-0042）。

### 可观测

Servlet 服务经 common-web 在服务原端口提供 Prometheus 指标。临时演练栈用 Grafana 查看请求、积压、连接池与网关上游状态，再通过请求 ID 和计费行 ID 定位故障。参见 [指标口径](observability/metrics.md) 和 [ADR-0029](adr/0029-observability-stack.md)。gateway-edge、risk-agent、llm-gateway 另接入分布式追踪，一次 Agent 请求在 Jaeger 里是一条 trace，参见 [调用链追踪](observability/tracing.md) 和 [ADR-0038](adr/0038-distributed-tracing.md)。

## 6. 运行时与部署

- 依赖：全部部署在远程环境，不在本机运行；Docker Compose 按 profile 分组（base、data），通过 docker context 或 SSH 隧道操作远程主机。
- 本机：只运行 IDE、代理、被开发服务（连接远程依赖）与单元测试。
- 调试：服务先在云端临时容器里连同 Testcontainers 依赖一起跑（`make dev-run S=<服务>`），需要真实链或常驻依赖时再到 dev-aws，见 `docs/cloud-debugging.md`。
- 交付：Jenkins（远程）构建镜像并通过 Helm 部署到远程 Kubernetes（k3s 或托管集群，见后续 ADR）。
- 网络与安全：依赖端口不对公网开放，经 VPN、SSH 隧道或安全组白名单访问；开发使用最小权限账号。
- JDK：flink-jobs 使用 JDK 21，其余使用 JDK 25。

## 7. 待决问题

见 `docs/adr/`，计划中的 ADR：001 版本组合，002 账本抽象与兼容性，003 Flink 运行时分离，004 时序库，005 服务拆分边界（已决定），006 幂等与并发控制，007 混合检索（已决定，T205），008 Agent 工具权限，009 CI 依赖扫描，010 网关鉴权与限流（T108），011 IoT 接入签名与 MQTT 客户端（已决定，T103；009 已被 T009 的依赖扫描占用），012 IoT 批次 Merkle Root 切分与幂等（T104）。 020 风控 Agent 提示词注入防护（已决定，T305）。
