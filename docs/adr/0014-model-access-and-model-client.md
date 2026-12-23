# ADR-0014 模型接入与 ModelClient

- 状态：已决定
- 日期：2026-12-09
- 关联任务：T201

> 编号说明：0007、0008 已预留给混合检索与 Agent 工具权限（见 ADR-0010 编号说明），0009–0013 已占用，故用 0014。

## 背景

P2 起业务代码要调模型（RAG 问答、向量化，P3 风控 Agent）。AGENTS.md 第 7 节要求业务代码只经 `ModelClient` 抽象调用，P4 再换成 llm-gateway。2026-12-09 用户已定（`docs/retro/p1.md` 4.1 节）：

- 国内：通义千问（阿里云百炼，北京地域），对话和向量化（text-embedding-v4）都用它；走 OpenAI 兼容协议。
- 海外：Claude Haiku 5.5（`claude-haiku-5-5`），走 Anthropic 原生协议。Anthropic 没有向量化模型，向量化统一走千问。
- API Key 只放各主机 `.env`、云端会话环境变量、Jenkins 凭据库，不放 Nacos。

还要回答 P1 复盘的 R7：Spring AI 2.0.3 按 Boot 4.1 编译，项目停在 Boot 4.0（ADR-001）。

## 备选方案

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：自建 `common-ai` 模块，定义中立的 `ModelClient`；底层用 Spring AI 的模型模块（`spring-ai-openai`、`spring-ai-anthropic`），由本模块自己装配，不用 Spring AI starter | 协议差异由 Spring AI 处理；不跑 Spring AI 的自动配置，R7 风险面最小；Key 读取、错误分类、日志都由我们控制 | 要自己写装配和错误映射 |
| B：直接用 Spring AI starter，业务代码用 `ChatClient` | 代码最少 | 业务代码绑在 Spring AI 类型上，P4 换 llm-gateway 要改调用方；两家 starter 同时在时各自抢 `ChatModel` Bean；自动配置按 Boot 4.1 编译（R7）；会读 `OPENAI_*`、`ANTHROPIC_*` 等通用环境变量 |
| C：不用 Spring AI，直接用两家官方 SDK 或手写 HTTP | 依赖最少 | 两套协议、重试、流式全要自己维护；放弃了 ADR-001 选 Spring AI 的初衷 |

## 决策

选 A。

- 接口：`ModelClient.chat(ChatRequest)`、`ModelClient.embed(EmbeddingRequest)`，请求和结果都是本模块的 record，调用方看不到 Spring AI 或厂商 SDK 的类型。`ChatRequest.provider` 为空时用默认厂商（`trustscf.ai.default-chat-provider`，默认 QWEN）；T207 的模型裁判可显式指定另一家。
- 协议差异：千问的 system 提示词是一条 system 消息、鉴权是 `Authorization: Bearer`；Claude 的 system 是请求顶层字段、鉴权是 `x-api-key` 加 `anthropic-version`；结束原因 `stop`/`end_turn`、`length`/`max_tokens` 统一成 `stop`、`length`。测试用本地假服务器检查两种协议真实发出的请求。
- 千问细节：对话请求固定带 `enable_thinking=false`（Qwen3 混合思考模型非流式调用不允许开思考）；向量化固定 `encoding_format=float`（兼容模式只接受 float，OpenAI SDK 可能默认 base64）、每批最多 10 条（text-embedding-v4 的上限），结果按输入顺序返回，维度只接受 64–2048 的 8 个档位，默认 1024。
- Key：`trustscf.ai.<厂商>.api-key` 为空时读 `TRUSTSCF_DASHSCOPE_API_KEY`、`TRUSTSCF_ANTHROPIC_API_KEY`。不用 `ANTHROPIC_API_KEY` 这类通用名：Claude Code 云端会话本身就设了 `ANTHROPIC_BASE_URL`，开发机上也可能有个人 Key。缺 Key 不阻止服务启动，调用时报 `NOT_CONFIGURED`。
- base URL 和 Key 总是显式传给 Spring AI。为空时 Spring AI 会退回读 `OPENAI_BASE_URL`、`ANTHROPIC_BASE_URL`、`ANTHROPIC_API_KEY` 环境变量，在云端会话里会把请求发到别处。
- 错误：统一成 `ModelClientException`，`kind` 为 `NOT_CONFIGURED`、`AUTH`、`BAD_REQUEST`、`RATE_LIMITED`、`UNAVAILABLE`、`INVALID_RESPONSE`，前两类和 `BAD_REQUEST` 不可重试。重试交给厂商 SDK（`trustscf.ai.max-retries`，默认 2，带退避）。异常消息只含厂商、类别、HTTP 状态码，不含厂商返回的错误正文（可能回显提示词）；原始异常也不作为 cause 保留（其消息带正文，日志会打印整条链），只保留去掉消息的类名与堆栈副本。
- 日志：每次调用一行，记厂商、模型、耗时、token 数；不记提示词和回答（AGENTS.md 第 7 节）。
- 超时默认 60 秒。连接由 SDK 的 OkHttp 连接池复用；从美国访问百炼北京节点仅 TLS 握手就约 1 秒（T201 实测），所以不要每次调用新建客户端。

- 补充（2026-12-10，T207）：增加厂商 `OPENAI`（`TRUSTSCF_OPENAI_API_KEY`），只用作评测裁判，让回答（千问）和判分不出自同一家（docs/retro/p1.md 4.1 第 5 条）。复用千问那套 OpenAI 兼容的 Spring AI 模型类，默认 `gpt-5.5`（用户选）。GPT-5 系是推理模型：发 `max_completion_tokens`（上限含推理 token，裁判给 8000），不认 `max_tokens`；只接受默认温度，所以请求没给温度时不发；`reasoning_effort` 可配，默认 `medium`。用户的 Claude Console 组织当时被暂停，所以没用 Claude 当裁判；恢复后 `--judge claude` 也可用。
- 补充（2026-12-10，T205，ADR-0007）：接口增加 `ModelClient.rerank(RerankRequest)`，千问 `qwen3-rerank`，经百炼 OpenAI 风格接口 `/compatible-api/v1/reranks`。Spring AI 没有重排模型，用 JDK `HttpClient` 直接调（显式走 JVM 代理设置）；错误映射与不记正文的规则同上，不重试，超时 10 秒。

## 后果

- 业务服务只加 `common-ai` 依赖、注入 `ModelClient`，不直接依赖 Spring AI 或厂商 SDK。P4 引入 llm-gateway 时换一个 `ModelClient` 实现（自动配置带 `@ConditionalOnMissingBean`），调用方不改。
- 新依赖：`spring-ai-openai`、`spring-ai-anthropic`（版本由 ADR-001 的 Spring AI BOM 管理），带入 openai-java 4.101.0、anthropic-java 2.75.0、OkHttp 4.12。两家 SDK 要求的 `error_prone_annotations`、`swagger-annotations` 版本不同，在 `services/pom.xml` 固定为较高版本；anthropic-java 要 `opentelemetry-api` 1.62，Boot 4.0 管到 1.55，在根 POM 的 requireUpperBoundDeps 中逐条豁免（Spring AI 已关闭该 SDK 自带的 OpenTelemetry）。
- R7：只用 Spring AI 的模型类，不加载它按 Boot 4.1 编译的自动配置；本模块 26 个单测在 Boot 4.0.10 + JDK 25 上通过。R7 对 `common-ai` 已关闭；以后若要用 `ChatClient`、advisor、向量库 starter，再单独复核。
- 补充（2026-12-22，T622，[ADR-0046](0046-streaming-answers.md)）：接口增加 `ModelClient.chatStream`，逐段交出对话文字。
- 补充（2026-12-23，T624，[ADR-0047](0047-embedding-and-rerank-backup.md)）：`EmbeddingRequest` 可指定 `<厂商>/<模型>`，增加 OpenAI 向量化（`text-embedding-3-large`）；`RerankResult` 带打分的厂商。
- 暂不做（T201 当时）：流式输出、工具调用、多模态、按调用方限额与计费（P4 llm-gateway 做）。
- 重新评估：千问或 Claude 改协议或改模型名时；P4 接 llm-gateway 时；Spring AI 升级时。

## 验证

- 单测 `services/common-ai`（`make verify`）：两种协议的请求格式、多轮对话、默认厂商路由、批量向量化与顺序、维度校验、401/429/5xx/529/400/超时/空回答的错误映射、不泄露提示词与 Key、缺 Key 时的行为、自动配置读 Key 的优先级。
- 真实调用 `ModelClientLiveIT`：需显式加 `-Dtrustscf.ai.live=true` 且有 Key 才运行，打印首次与 p50 延迟；否则跳过，`make test-integration` 不会因为环境里有 Key 就花钱或依赖厂商账号状态。
- 连通性与延迟：`make ai-probe`（`tools/ai-probe/probe.sh`），结果记在 `docs/tasks/T201.md`。
