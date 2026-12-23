# 重建检索索引

改了切片长度、重叠、文档开头长度、向量维度、向量模型，或改了切片、向量输入、ES 映射的代码之后，用本页的命令把已有文档按新规则重建一遍。设计理由见 [ADR-0041](../adr/0041-index-generations.md)。

## 什么时候需要

- 服务日志出现 `Index generation … was built with … but the service is configured for …`。
- `make index-status` 显示 `OTHER rules or settings`。
- 从 T617 之前的版本升级后，会提示一次：旧索引是哪套规则建的已无从得知。

改代码时如果忘了提高 `IndexRules.VERSION`，`make verify` 里的 `IndexRulesTest` 会失败并说明怎么改。

## 命令

需要 `curl`、`jq`。

```bash
export KNOWLEDGE_URL=http://localhost:8083   # 直连 knowledge，只在可信网络里用
# 经网关：KNOWLEDGE_URL 指向网关，并设置带 OPERATOR 角色的令牌
# export TRUSTSCF_OPERATOR_TOKEN=$(ROLES=OPERATOR services/gateway-edge/scripts/dev-token.sh ops-001)

make index-status                       # 每一代索引的参数、进度、还差多少文档
make index-rebuild                      # 建新索引，等它建完，切过去
make index-rebuild ARGS="--no-switch"   # 只建不切；之后不带参数再执行一次就会切换
make index-rollback                     # 切回上一个索引
make index-drop                         # 删掉备用索引（约 2 分钟后真正删除），之后不能再回滚
```

**重建会把每个文档的最新版本重新向量化，按千问的 token 计费。** 大批量重建前先估算用量。

建完到切换之间检索结果不变。切换后旧索引留作备用，新导入的文档两边都写，所以随时可以回滚，也不会丢新文档；代价是存储约翻倍、新文档向量化两次。确认效果后执行 `make index-drop`。

## 常见情况

| 现象 | 原因与处理 |
|---|---|
| `versions waiting` 一直不减 | 模型、Milvus 或 ES 不可用，服务会自动重试。用 `GET /api/knowledge/ops/index` 看进度，用服务日志看原因 |
| `cannot be completed`，并列出文档 | 这些文档的原文丢失或被改。恢复 S3 里的原文，或导入新版本，再执行 `make index-rebuild`。检索仍用旧索引 |
| 409 `INDEX_STANDBY_EXISTS` | 上次的旧索引还留着。确认不再需要回滚后 `make index-drop`，再重建 |
| 409 `INDEX_GENERATION_BEHIND` | 目标索引还缺文档。等它补齐再切 |
| 等待超时 | 服务在后台继续建。再执行一次 `make index-rebuild` 接着等，或用 `INDEX_WAIT_SECONDS` 调长 |
| `vectors still missing` 或 `without the vectors of one model` | 这些文档已能检索，只差其中一个向量模型的那份。模型恢复后自动补齐，不用操作。一直不减就看服务日志：可能是那家欠费或限流 |

## 换向量模型，或加一个备用模型

向量模型记在每一代索引上，改配置后重建即可，过程与上面相同。

```bash
# knowledge 的环境变量，改后重启，再重建
TRUSTSCF_KNOWLEDGE_EMBEDDING_BACKUP_MODEL=openai/text-embedding-3-large
make index-rebuild
```

配了备用模型后，每个文档向量化两次，原文会发给两家厂商。千问停用时，新文档照常建索引，检索自动改用备用向量。想关掉就清空变量再重建一次。经 llm-gateway 调用时，网关也要有 `TRUSTSCF_OPENAI_API_KEY`。设计理由见 [ADR-0047](../adr/0047-embedding-and-rerank-backup.md)。
