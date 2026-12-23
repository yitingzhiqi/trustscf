# TrustSCF

[![CI](https://github.com/yitingzhiqi/trustscf/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/yitingzhiqi/trustscf/actions/workflows/ci.yml)
[![Unit test coverage](https://raw.githubusercontent.com/yitingzhiqi/trustscf/badges/coverage.svg)](https://github.com/yitingzhiqi/trustscf/actions/workflows/ci.yml?query=branch%3Amain)
[![Live demo](https://github.com/yitingzhiqi/trustscf/actions/workflows/static-demo-pages.yml/badge.svg?branch=main)](https://yitingzhiqi.github.io/trustscf/)

**Trusted supply-chain finance platform with AI.** Java microservices that combine IoT data ingestion, consortium-chain anchoring and AI applications (RAG, risk Agent, LLM gateway). A portfolio project; all data is synthetic.

**[Try it in the browser](https://yitingzhiqi.github.io/trustscf/)** (static replay of recorded answers) · [API reference](https://yitingzhiqi.github.io/trustscf/api-docs/) · [Demo videos](#demo-videos) · [Architecture](docs/01-architecture.md) · [Run guide](docs/guide.md) · [中文说明](#中文说明)

| Measured result | Value | Report |
|---|---|---|
| RAG on 30 hard questions (colloquial, multi-hop, cross-document) | All evidence in the top 5 for **80%**; **23/25** and 22/25 answered correctly in two runs; 5/5 near-miss questions refused. Template questions: Recall@5 1.00 with 9 documents, 0.96 with 33 | [RAG evaluation](docs/eval/rag-hard-2026-12-22.md) |
| Risk Agent, rule-graded runs passed | **307/310** (31 tasks × 10, Qwen), including prompt-injection tasks 70/70. On 7 tasks written for known failures, checks in code raised passes **31/70 → 70/70** | [Agent code checks](docs/eval/agent-code-checks-2026-12-22.md) |
| Same task asked 10 times, same recommendation | **9/12 → 11/12** financing reviews; malformed answers 8/120 → 0/120 | [Agent consistency](docs/eval/agent-consistency-2026-12-22.md) |
| IoT ingest at 100 readings/s | p99 **10.7 s → 0.49 s**, loss 7.5% → 0, after moving from one thread to 8 per-device lanes | [Load tests](docs/perf/pc2-baseline.md) |

## Architecture

![Architecture: devices and the browser enter through EMQX and gateway-edge; business services share events over Kafka; hashes go through ledger to the FISCO BCOS chain; AI services reach models only through llm-gateway](docs/architecture.svg)

Simplified: MySQL, Redis and SeaweedFS (S3 originals) are left out, as are the services' smaller calls to each other. See [`docs/01-architecture.md`](docs/01-architecture.md) for the full data flow.

## Demo videos

[![TrustSCF demo video (8:39, Chinese narration and subtitles)](docs/demo/video-cover.jpg)](https://www.youtube.com/watch?v=3yjYNl03ero)

Command line (8:39, Chinese, AI narration): <https://www.youtube.com/watch?v=3yjYNl03ero>

In the browser (5:13, Chinese, AI narration): <https://www.youtube.com/watch?v=HVVjD4-uU7Y>

## Browser demo

`make demo-web` starts the backend, gateway-edge and the pages in a throwaway cloud session; the whole story then runs in the browser ([guide](docs/demo/web.md)). Screens from one run (synthetic data, real Qwen answers):

| | |
|---|---|
| ![Overview: all seven stages of one shipment done](docs/demo/web-overview.jpg) | ![Receivable and financing: every step by the right party, settled](docs/demo/web-financing.jpg) |
| Overview: one shipment from shipping to reconciliation | Receivable and financing, each step by its own party |
| ![Risk Agent: advice with checked evidence, the funder decides](docs/demo/web-risk-agent.jpg) | ![IoT: original readings re-hashed and matched with the chain](docs/demo/web-iot.jpg) |
| Risk Agent advises; only the funder's confirmation approves | Device readings re-hashed from storage and matched on chain |
| ![Four-party reconciliation: flagged cells](docs/demo/web-reconcile.jpg) | ![Document Q&A: contract and policy disagree, both cited](docs/demo/web-knowledge.jpg) |
| Four-party reconciliation with every kind of discrepancy | Document Q&A: conflicting sources cited side by side |

## Query it from Claude (MCP)

`mcp-server` offers eleven read-only tools over the [Model Context Protocol](https://modelcontextprotocol.io): orders, receivables, batch temperature, reconciliation, documents and chain records. An MCP client connects through gateway-edge with the caller's own token and sees only what that caller may see ([guide, Chinese](docs/mcp.md), [ADR-0050](docs/adr/0050-mcp-server.md)).

## Demo story

A batch of cold-chain fruit goes from shipment to financing settlement:

1. IoT devices report temperature and location; each batch is hashed into a Merkle root and anchored on chain.
2. On receipt, an accounts receivable is created and confirmed on chain.
3. Four parties reconcile their records.
4. A risk Agent recommends a financing decision; a human confirms before funds are released.
5. Contracts and policies are searchable with RAG, and any document can be checked for tampering.

## Repository layout

| Path | Content |
|---|---|
| `services/` | Microservices: gateway-edge, iot-ingest, scf-core, reconcile, ledger, knowledge, risk-agent, llm-gateway, mcp-server |
| `flink-jobs/` | Stream jobs (JDK 21) |
| `contracts/` | Solidity contracts and interface notes |
| `spikes/` | One-off compatibility experiments; never depended on by `services/` |
| `deploy/` | Compose, Helm, Kubernetes and Jenkins configuration |
| `tools/` | Synthetic data generators, load-test scripts |
| `docs/` | Overview, architecture, ADRs, tasks, workflow, performance reports |

Start with [`docs/00-overview.md`](docs/00-overview.md) and [`docs/01-architecture.md`](docs/01-architecture.md). AI coding agents start with [`AGENTS.md`](AGENTS.md).

## Conventions

- Java base package / Maven groupId: `io.github.yitingzhiqi.trustscf`
- Code, comments, commit messages and API docs in English; `docs/` in Chinese.
- `main` is protected: every change goes through a pull request (see [`docs/branch-protection.md`](docs/branch-protection.md)).
- Branches: `feature/Txxx-short-desc`, fixes `fix/Txxx-short-desc`.

### Commit messages

We follow [Conventional Commits 1.0.0](https://www.conventionalcommits.org/en/v1.0.0/):

```
<type>(<scope>): <summary in imperative mood, lower case, no period>

[optional body: what and why]

[optional footer: BREAKING CHANGE: ..., Refs: T003]
```

| Type | Use for |
|---|---|
| `feat` | A new feature |
| `fix` | A bug fix |
| `docs` | Documentation only |
| `test` | Adding or fixing tests |
| `refactor` | Code change that neither fixes a bug nor adds a feature |
| `perf` | Performance improvement |
| `build` | Build system or dependencies |
| `ci` | Jenkins / CI configuration |
| `chore` | Other maintenance (repo hygiene, tooling) |

Scope is a service or area name: `scf-core`, `ledger`, `iot-ingest`, `knowledge`, `risk-agent`, `llm-gateway`, `mcp-server`, `flink-jobs`, `contracts`, `deploy`, `docs`, `repo`.

Examples:

```
feat(scf-core): add receivable state machine
fix(ledger): retry anchoring when chain node times out
docs(adr): record ADR-001 version matrix
```

## Quick start

Prerequisite: JDK 25 on `PATH`. Maven is fetched by the wrapper (`./mvnw`).

```bash
make help              # list targets
make verify            # compile, unit tests, static checks (no containers); CI runs it on every pull request
make coverage          # make verify plus the unit test coverage report of services/ (JaCoCo)
make dependency-scan   # known vulnerabilities (OWASP Dependency-Check); also runs weekly on GitHub Actions
make test-integration  # + integration tests with Testcontainers; run on the remote/CI host only
```

See the [deployment, verification, and demo guide](docs/guide.md) for cloud session setup, demos, and cleanup. All middleware runs on a remote host, never on the developer machine.

## Security

Never commit secrets. Connection settings live in `.env` (ignored by Git); only `.env.example` is committed.

---

## 中文说明

TrustSCF 是一个可信供应链金融智能平台：Java 微服务，加上 IoT 数据采集、联盟链存证，以及 RAG、风控 Agent 与 LLM 网关等 AI 应用。本项目为求职作品集，全部使用合成数据。

[在线点一点演示网页](https://yitingzhiqi.github.io/trustscf/)（静态版，回放录制的真实返回）。架构图见上方 [Architecture](#architecture)。

实测数据：

- 文档问答：30 道难题（口语化、多跳、跨文档比较）中，前 5 条找齐全部依据的占 80%，两轮分别答对 23/25、22/25，5 道近似无答案题全部拒答；模板题 Recall@5 在 9 份文档时为 1.00，33 份时为 0.96，见 [RAG 评测](docs/eval/rag-hard-2026-12-22.md)。
- 风控 Agent：31 个任务各跑 10 次，千问按规则判分通过 307/310，其中注入题 70/70；针对已知错误新写的 7 题，用代码核对后从 31/70 提高到 70/70，见 [Agent 代码核对评测](docs/eval/agent-code-checks-2026-12-22.md)。同一题问 10 次，建议全部一致的融资题从 9/12 提高到 11/12，见[一致性评测](docs/eval/agent-consistency-2026-12-22.md)。
- IoT 接入：每秒 100 条读数下，由单线程改为按设备分 8 道后，p99 从 10.7 秒降到 0.49 秒，丢失从 7.5% 降到 0，见[压测报告](docs/perf/pc2-baseline.md)。

顶部的覆盖率徽章只统计 `services/` 的单元测试，不含 Testcontainers 集成测试；分模块表在 [CI 运行页](https://github.com/yitingzhiqi/trustscf/actions/workflows/ci.yml?query=branch%3Amain)。

当前阶段：P1–P6 已交付，包括四场端到端演示（IoT 存证与应收融资、文档问答、风控 Agent、LLM 网关）、压测、可观测性、运行指南和浏览器演示页（Vue 3，`web/`）。构建用 JDK 25 + Maven，版本矩阵见 ADR-001，常用命令见上方 Quick start。

演示视频（中文 AI 配音与字幕）：命令行版 8 分 39 秒 <https://www.youtube.com/watch?v=3yjYNl03ero>；网页版 5 分 13 秒 <https://www.youtube.com/watch?v=HVVjD4-uU7Y>

部署、验证与演示见[运行指南](docs/guide.md)。浏览器演示：`make demo-web` 在云端临时会话起好后端、网关与网页，整条故事在浏览器里走完，截图见上方 Browser demo，说明见 [docs/demo/web.md](docs/demo/web.md)。

### 演示故事

一批冷链水果从发货到融资结清：IoT 设备上报数据，按批次生成 Merkle Root 上链；收货后生成应收账款并确权上链；四方对账；风控 Agent 给出融资建议，人工确认后放款；全程可用 RAG 查询合同与制度，并校验文档是否被篡改。

### 目录

见上方英文表格。设计文档在 `docs/`，AI 编码代理的规则在 `AGENTS.md`。

### 约定

- Java 包名与 Maven groupId：`io.github.yitingzhiqi.trustscf`
- 代码、注释、提交信息、API 文档用英文；`docs/` 用中文。
- `main` 受保护，所有改动经 PR 合并，设置步骤见 `docs/branch-protection.md`。
- 分支名：`feature/Txxx-短描述`，修复用 `fix/Txxx-短描述`。

### 提交规范

使用 [Conventional Commits 1.0.0](https://www.conventionalcommits.org/zh-hans/v1.0.0/)，格式为 `<类型>(<范围>): <英文祈使句摘要>`。类型与范围的取值见上方英文表格。例如：

```
feat(scf-core): add receivable state machine
```

### 安全

不提交任何密钥。连接信息放 `.env`（已被 Git 忽略），仓库只提交 `.env.example`。
