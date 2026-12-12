# 路线图与当前状态

更新于 2026-12-12。本页是项目进度的总入口：各阶段做了什么、现在到哪了、下一步候选。
各任务文件（`docs/tasks/Txxx.md`）里的「状态」行写于开发当时，多数停在「待评审」；以本页和 Git 合并记录为准。

## 1. 一句话状态

P0–P5 已全部完成，四场端到端演示（`make demo-p1` 到 `make demo-p4`）和演示视频（[YouTube，8 分 39 秒](https://www.youtube.com/watch?v=3yjYNl03ero)）可用。
唯一未合并的规划内工作是 T010 的 k3s 部署（PR #9），留到交付主机再做。

## 2. 阶段时间线

```mermaid
gantt
    title TrustSCF 阶段时间线（2026-12）
    dateFormat YYYY-MM-DD
    axisFormat %m-%d
    P0 准备与兼容性验证 :done, p0, 2026-12-08, 1d
    P1 业务与链        :done, p1, 2026-12-09, 1d
    P2 RAG 文档问答     :done, p2, 2026-12-10, 1d
    P3 风控 Agent      :done, p3, 2026-12-11, 1d
    P4 LLM 网关        :done, p4, 2026-12-11, 2d
    P5 高并发与收尾     :done, p5, 2026-12-12, 1d
```

```mermaid
flowchart LR
    P0[P0 准备] --> P1[P1 业务与链<br/>US-1 US-2 US-3]
    P1 --> P2[P2 RAG<br/>US-4]
    P2 --> P3[P3 风控 Agent<br/>US-5]
    P3 --> P4[P4 LLM 网关<br/>PC-1]
    P4 --> P5[P5 压测 可观测 演示<br/>PC-2]
    P5 -.-> P6[下一阶段候选]
```

## 3. 各阶段任务

图例：✅ 已合并　⏸ 暂缓　—— 未单独做

### P0 准备与兼容性验证

| 任务 | 内容 | 状态 |
|---|---|---|
| T001 | 仓库与目录骨架 | ✅ |
| T002 | 规则文件与文档骨架（AGENTS.md、CLAUDE.md） | ✅ |
| T003 | JDK 25 与框架版本矩阵（[ADR-0001](adr/0001-build-tool-and-version-matrix.md)） | ✅ |
| T004 | 第三方库兼容性验证 | ✅ |
| T005 | 远程依赖编排（Docker Compose，SeaweedFS 替代 MinIO） | ✅ |
| T006 | FISCO BCOS 与 LedgerService 草案（[ADR-0002](adr/0002-ledger-service-and-fisco-bcos.md)） | ✅ |
| T007 | Flink 运行环境（JDK 21，[ADR-0003](adr/0003-flink-jdk21-runtime.md)） | ✅ |
| T008 | 时序库对比，选 ClickHouse（[ADR-0004](adr/0004-time-series-database.md)） | ✅ |
| T009 | Jenkins 流水线骨架（[ci-jenkins.md](ci-jenkins.md)） | ✅ |
| T010 | Kubernetes 最小部署（Helm + k3s） | ⏸ PR #9，留到交付主机 |
| T011 | 双工具评审流程打通（[workflow.md](workflow.md)） | ✅ |
| T012 | 压测基线（[baseline-p0.md](perf/baseline-p0.md)） | ✅ |
| T013 | P0 验收与复盘 | —— 并入 P1 规划，没有单独的 P0 复盘 |
| T014 | 远程环境准备与安全接入（[environments.md](environments.md)） | ✅ |

### P1 业务与链（复盘：[retro/p1.md](retro/p1.md)，演示：[demo/p1.md](demo/p1.md)）

| 任务 | 内容 | 状态 |
|---|---|---|
| T101 | 微服务公共骨架与服务边界（[ADR-0005](adr/0005-service-boundaries.md)） | ✅ |
| T102 | ledger：LedgerService 实现与本地消息表 | ✅ |
| T103 | 设备模拟器与 iot-ingest 接入（[ADR-0011](adr/0011-iot-ingest-mqtt-and-device-signatures.md)） | ✅ |
| T104 | Flink 批次 Merkle Root 与上链（[ADR-0012](adr/0012-iot-batch-merkle-anchoring.md)） | ✅ |
| T105 | scf-core 订单、收货与应收状态机（[ADR-0006](adr/0006-scf-core-idempotency-and-concurrency.md)） | ✅ |
| T106 | 融资申请与超额融资防护 | ✅ |
| T107 | reconcile 四方对账（[ADR-0013](adr/0013-reconcile-matching-and-arbitration.md)） | ✅ |
| T108 | gateway-edge 鉴权与限流（[ADR-0010](adr/0010-gateway-edge-auth-and-rate-limit.md)） | ✅ |
| T109 | P1 端到端演示与验收 | ✅ |
| T110 | P1–P3 演示接入临时 FISCO 真链（`CHAIN=fisco`） | ✅ |
| T111 | scf-core 业务事件与对账凭据自动生成 | ✅ |
| T112 | scf-core 按调用方角色授权 | ✅ |
| T113 | 运输结束时关闭批次的最后一个窗口 | ✅ |
| T114 | IoT 接入按设备分道并发（[ADR-0030](adr/0030-iot-ingest-device-lanes.md)） | ✅ |

### P2 RAG 文档问答（复盘：[retro/p2.md](retro/p2.md)，演示：[demo/p2.md](demo/p2.md)）

| 任务 | 内容 | 状态 |
|---|---|---|
| T201 | Spring AI 兼容 spike 与 ModelClient（[ADR-0014](adr/0014-model-access-and-model-client.md)） | ✅ |
| T202 | Milvus 与 Elasticsearch 常驻部署（[ADR-0017](adr/0017-search-stores-on-kamatera.md)） | ✅ |
| T203 | knowledge 服务骨架、文档导入与存证（[ADR-0015](adr/0015-knowledge-document-import.md)） | ✅ |
| T204 | 切片、向量化与关键词索引（[ADR-0016](adr/0016-knowledge-chunking-and-indexing.md)） | ✅ |
| T205 | 混合检索与重排（[ADR-0007](adr/0007-hybrid-retrieval.md)） | ✅ |
| T206 | 带引用问答、无依据拒答、哈希核验（[ADR-0018](adr/0018-grounded-answering.md)） | ✅ |
| T207 | 文档问答评测（[评测报告](eval/p2-rag-2026-12-10.md)） | ✅ |
| T208 | P2 端到端演示与复盘 | ✅ |
| T209 | 排序、冲突处理与检索调试输出（[ADR-0019](adr/0019-chunk-document-lead-and-conflicting-sources.md)） | ✅ |

### P3 风控 Agent（复盘：[retro/p3.md](retro/p3.md)，演示：[demo/p3.md](demo/p3.md)）

| 任务 | 内容 | 状态 |
|---|---|---|
| T301 | risk-agent 骨架与工具调用（[ADR-0008](adr/0008-agent-tool-calling-and-permissions.md)） | ✅ |
| T302 | 只读工具 | ✅ |
| T303 | 风控建议与人工确认 | ✅ |
| T304 | 运行审计落库、摘要上链与问答幂等 | ✅ |
| T305 | 提示词注入防护（[ADR-0020](adr/0020-agent-prompt-injection-defense.md)） | ✅ |
| T306 | 任务集与评测（[ADR-0021](adr/0021-agent-evaluation.md)，[评测报告](eval/p3-agent-2026-12-11.md)） | ✅ |
| T307 | P3 端到端演示与复盘 | ✅ |
| T308 | 对账区分未到期未付款（R18） | ✅ |

### P4 LLM 网关（复盘：[retro/p4.md](retro/p4.md)，演示：[demo/p4.md](demo/p4.md)）

| 任务 | 内容 | 状态 |
|---|---|---|
| T401 | 网关骨架（[ADR-0022](adr/0022-llm-gateway-skeleton.md)） | ✅ |
| T402 | 多模型路由与熔断降级（[ADR-0023](adr/0023-llm-gateway-routing-and-circuit-breaker.md)） | ✅ |
| T403 | 按调用方限流与日配额（[ADR-0024](adr/0024-llm-gateway-rate-limit.md)） | ✅ |
| T404 | 精确匹配响应缓存（[ADR-0025](adr/0025-llm-gateway-exact-cache.md)） | ✅ |
| T405 | 出网前脱敏、回答还原（[ADR-0027](adr/0027-llm-gateway-redaction.md)） | ✅ |
| T406 | 用量记账与计费（[ADR-0028](adr/0028-llm-gateway-usage-billing.md)） | ✅ |
| T407 | 对接 OpenAI Responses API（[ADR-0026](adr/0026-llm-gateway-openai-responses.md)） | ✅ |
| T408 | P4 端到端演示与复盘 | ✅ |

### P5 高并发专项与收尾（还没有复盘文档）

| 任务 | 内容 | 状态 |
|---|---|---|
| T501 | PC-2 四类场景压测与基线（[pc2-baseline.md](perf/pc2-baseline.md)） | ✅ |
| T502 | 可观测：仪表盘、告警、上游故障演练（[ADR-0029](adr/0029-observability-stack.md)，[演练记录](observability/drill-T502.md)） | ✅ |
| T503 | 演示环境一轮运行、健康检查与清理核对（[demo/env.md](demo/env.md)） | ✅ |
| T504 | 部署、验证与演示文档（[guide.md](guide.md)） | ✅ |
| T505 | 演示视频 | ✅ |

## 4. 仍在跟踪的风险

完整风险表见各阶段复盘第 2 节，这里只列 P4 之后仍开着的：

| # | 风险 | 状态 |
|---|---|---|
| R22 | 网关是集中入口，多一跳延迟 | 待验证（T501 S4 用桩上游测过，未测真实上游） |
| R23 | 云端会话不能稳定直连 DeepSeek，真实跨厂商降级只测过一次 | 观察 |
| R24 | 计费 fail-open 可能漏记，DeepSeek 按高峰价估算 | 已知 |
| R25 | 脱敏只覆盖四类标识与部分对话字段 | 已知 |
| R26 | 语义缓存未实现 | 待评估 |
| R27 | 各厂商 Key 集中在网关 | 观察 |

## 5. 下一阶段候选（未排期，待用户定）

| 候选 | 内容 | 依赖 |
|---|---|---|
| P5 复盘与面试讲解稿 | 写 `docs/retro/p5.md`（结果、风险、ADR 状态），再整理一份按演示故事讲的面试讲解稿和常见追问 | 无 |
| 交付主机部署 | 合并 PR #9（T010 Helm + k3s），Jenkins 流水线部署到远程 k3s | 交付主机 |
| 分布式追踪 | 引入 OpenTelemetry，跨服务追踪一条请求；ADR-0029 当时选了 requestId + 日志定位，要做需先改 ADR | 无 |
| 补齐 NVD Key | Jenkins 依赖扫描（`make dependency-scan`）因 `NVD_API_KEY` 为空失败，补上后重跑 | 用户在 Jenkins 配置凭据 |

## 6. 文档导航

| 想了解 | 看这里 |
|---|---|
| 目标、范围、非目标 | [00-overview.md](00-overview.md) |
| 服务边界、数据流、契约 | [01-architecture.md](01-architecture.md) |
| 怎么部署、验证、跑演示 | [guide.md](guide.md)、[demo/](demo/) |
| 为什么这么选 | [adr/](adr/)（0001–0030） |
| 每个任务的验收标准 | [tasks/](tasks/) |
| 各阶段复盘 | [retro/](retro/) |
| 压测、评测、可观测 | [perf/](perf/)、[eval/](eval/)、[observability/](observability/) |
| 远程环境与 CI | [environments.md](environments.md)、[ci-jenkins.md](ci-jenkins.md)、[cloud-debugging.md](cloud-debugging.md) |
| 协作流程与评审 | [workflow.md](workflow.md)、[review/](review/)、[../AGENTS.md](../AGENTS.md) |
| 领域细节 | [iot/](iot/)、[reconcile/matching-rules.md](reconcile/matching-rules.md) |
