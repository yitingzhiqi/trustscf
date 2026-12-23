# ADR-0047 向量化与重排的备用厂商

- 状态：已决定
- 日期：2026-12-23
- 关联任务：[T624](../tasks/T624.md)
- 更新：[ADR-0014](0014-model-access-and-model-client.md)（调用方可以指定向量模型）、[ADR-0023](0023-llm-gateway-routing-and-circuit-breaker.md)（重排可降级，欠费也算降级原因）、[ADR-0041](0041-index-generations.md)（可以换向量模型），其余决定不变

## 背景

对话早就能从千问切到 DeepSeek，向量化和重排却只有阿里云百炼一家（P2 复盘 R10）。百炼不可用时，新文档建不了索引，检索退回纯 BM25。2026-12-22 百炼账号欠费停用了一天，这不是假设。

两种能力的难点不同：

- **向量不能混用。** 每个模型有自己的向量空间，维度相同也不能互相比较。拿 OpenAI 的查询向量去查千问的集合，会返回看似正常、实际随机的结果。所以不能像对话那样在网关里悄悄换一家。
- **重排没有存量数据**，每次请求独立，可以换。但已有 Key 的 OpenAI、DeepSeek 都没有重排接口。

## 备选方案

**1. 向量化**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A 网关自动换厂商 | 调用方不用改 | 向量空间不同，检索结果悄悄变错。排除 |
| B 平时只用千问，故障时用备用模型全量重建 | 平时不多花钱 | 重建要时间，恰好在故障时最不想等；查询在重建完之前没有向量 |
| C 每片存两份向量，各在自己的集合里，查询时用哪个模型就查哪个集合（选中） | 故障时立即可用 | 向量化费用与 Milvus 存储多一份；原文也发给第二家 |
| D 自己部署开源向量模型 | 不依赖外部厂商 | 现有服务器内存放不下 |

**2. 重排**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A 新接一家重排厂商（Cohere、Jina 等） | 分数刻度接近 | 多一家账号与 Key |
| B 让已接入的对话模型给每段打分（选中） | 不加厂商 | 慢约一倍，分数刻度不同 |
| C 不重排 | 最简单 | 就是现状，质量下降 |

## 决策

### 向量化：双份向量，默认关

- `EmbeddingRequest` 增加可选的 `model`（`<厂商>/<模型>`），不填就是原来的千问模型。网关的 `/v1/embeddings` 接受 `qwen` 与 `openai`，**从不降级**：换不换、换了查哪个集合，只有存向量的服务才知道。
- 每一代索引记录自己的向量模型和可选的备用模型。配置 `TRUSTSCF_KNOWLEDGE_EMBEDDING_BACKUP_MODEL=openai/text-embedding-3-large` 后执行 `make index-rebuild` 生效，备用向量放在 `<集合名>_backup`。**默认不配**：文档原文会发给第二家厂商，费用也多一份，由部署的人决定。
- 因为模型记在每一代上，换主向量模型现在也是一次普通的重建，ADR-0041 的这条限制取消。
- **索引**：任一模型写成功就发布，缺哪份记在 `kn_index_state.missing_vectors`，后台按原有的租约与退避只补那一份。两家都失败才像以前一样等待。
- **检索**：首选模型失败，或 3 秒（`backup-after`）内没有返回，就用备用模型查备用集合，响应的 `degraded` 写 `VECTOR_PRIMARY`。两家都失败才写 `VECTOR` 并退回 BM25。
- 一个模型失败后 30 秒内（`pause-after-failure`）排到最后，免得每次检索都先等它。只在有另一个模型时才跳过。
- **切换条件**：目标代若缺在用代已有的那份向量，也算没建完，拒绝切换。

### 重排：网关降级到对话模型

- 千问重排失败，或 4 秒（`primary-timeout`）没有返回，网关让 `trustscf.llm-gateway.rerank.fallback`（默认 `deepseek/deepseek-flash`）给每段打 0–1 分，再转回重排接口的格式。漏掉一段或分数越界，整个回答作废。
- 打分请求走对话的脱敏、熔断、指标与计费。结果不进缓存。
- 对话模型的分数与 `qwen3-rerank` 刻度不同，**只用来排序**。knowledge 从响应头知道是谁打的分，写 `RERANK_PRIMARY`，并跳过“最高分低于 0.3 就拒答”这条规则：那个阈值是用千问分数标定的。只有文档级分数来自替补时，片段分数仍是千问的，阈值照常生效，记 `DOCUMENT_RERANK`。模型自己仍可拒答，没有合法引用也仍拒答。

### 欠费算降级原因

百炼欠费返回 4xx 和错误码 `Arrearage`（[错误码文档](https://help.aliyun.com/zh/model-studio/error-code)），ADR-0023 原先把它当调用方的错误直接透传，于是那天对话也没有切走。现在任何 4xx 只要带这个错误码就降级，原因 `upstream_arrears`，熔断记为失败。对话与重排都适用。

### 熔断时向量请求不等待

真实测试发现：两家都不可用时，网关返回 503 加 `Retry-After: 30`，厂商 SDK 会照着睡，每次检索都等满 10 秒才退回 BM25。向量接口熔断时网关现在加 `X-Should-Retry: false`（OpenAI SDK 认这个头），检索立即走下一步。这在只有一家厂商时同样有效。

## 后果

- 开启备用后，每片向量化两次，Milvus 占用约翻倍，原文发给两家厂商。向量与重排请求仍不脱敏（ADR-0044）；重排降级走对话，会脱敏。
- 备用厂商也会欠费或限流。它平时每次导入都在用，出问题会体现在 `missingVectors` 上，不会等到要用时才发现。
- 重排降级只在经过网关时有。直连模式下重排失败仍保持融合顺序。
- 切片规则改了、重建之前，补上的那份向量会按新规则切片，与已发布的片可能对不齐，重建后消失（ADR-0041 已有的同类限制）。
- 升级前若把 `trustscf.ai.qwen.embedding-model` 设成过别的模型，要手工改 `kn_index_generation.vector_model`，V4 迁移默认填 `qwen/text-embedding-v4`。
- 重新评估：有了带重排接口的第二家厂商时；文档多到双份向量的费用可观时。

## 验证

| 内容 | 测试 | 运行方式 |
|---|---|---|
| 向量各进各的集合；一家失败照常发布并记缺口；补齐、暂停、两家都失败、补到一半被新版本取代 | `IndexDispatcherTest`、`ModelPausesTest` | `make verify` |
| 检索切到备用模型与备用集合；首选卡住；两家都失败退回 BM25 | `HybridSearchServiceTest` | `make verify` |
| 替补分数不触发拒答阈值 | `AnswerServiceTest` | `make verify` |
| 重排降级、超时、回答不完整、脱敏、欠费；向量从不降级；熔断时不让 SDK 等 | `RerankFallbackTest`、`ProxyRoutingTest`、`ModelClientGatewayTest` | `make verify` |
| 真实 MySQL、Milvus、ES 上：备用没补齐不许切换；首选停用时新版本照常可搜；恢复后自动补齐；删除时两个集合都删；V3 数据迁移到 V4 | `IndexRebuildIT`、`IndexStateMigrationIT` | `make test-integration` |

真实模型的小规模结果见 [docs/eval/model-outage-2026-12-23.md](../eval/model-outage-2026-12-23.md)。
