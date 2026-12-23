# knowledge

Document store for the P2 question answering (US-4). T203: each version's original goes to S3 (SeaweedFS),
its SHA-256 is anchored through the ledger under `DOC:<docId>:v<version>`, and a version can be verified
against the chain at any time. T204: each version is chunked, embedded and indexed in Milvus (vectors) and
Elasticsearch (BM25) in the background. T205: hybrid search over the latest indexed version of every
document (vector + BM25, RRF fusion, model rerank). T206: grounded answers that cite verified passages.
T617: the index can be rebuilt with new rules next to the running one and switched, or rolled back.
Design: ADR-0015, ADR-0016, ADR-0007, ADR-0018, ADR-0041.

## API

All under `/api/knowledge/documents`; errors use the common-web format (RFC 9457 + `code` + `requestId`).

| Method and path | Purpose |
|---|---|
| `POST /{docId}/versions?title=...&type=CONTRACT\|POLICY\|OTHER` | Import. The body is the original itself: `Content-Type: text/markdown` or `text/plain`, UTF-8, at most `max-document-size` (1 MB). 201 with the new version, 200 with the existing one when these bytes were imported before. |
| `GET /{docId}` | Every version, oldest first, and the latest version number |
| `GET /{docId}/versions/{v}` | One version's metadata and anchor state |
| `GET /{docId}/versions/{v}/content` | The original, byte for byte; header `X-Content-SHA256` is the recorded hash |
| `GET /{docId}/versions/{v}/verification` | Re-hash the original from S3 and compare with the chain: `MATCH`, `MISMATCH`, `NOT_ANCHORED` or `ORIGINAL_MISSING` |
| `GET /{docId}/versions/{v}/index` | Index state: `status`, `attempts`, `error`, `chunks`, `indexedAt` (see below) |
| `GET /{docId}/versions/{v}/chunks` | The chunks of the version, recomputed from the original: `chunkId`, `seq`, `sectionPath`, `text`, `startOffset`, `endOffset` |

`docId` is a generated identifier (`[a-z0-9][a-z0-9-]{0,47}`, e.g. `contract-purchase-0001`): it ends up on
chain, readable by every consortium member, so it never carries a name or other personal data. The title
is stored only in knowledge's own database.

```bash
curl -s -X POST 'localhost:8083/api/knowledge/documents/contract-0001/versions?type=CONTRACT&title=%E9%87%87%E8%B4%AD%E5%90%88%E5%90%8C' \
  -H 'Content-Type: text/markdown; charset=UTF-8' --data-binary @contract-0001.md
curl -s localhost:8083/api/knowledge/documents/contract-0001/versions/1/verification
```

### Import answer

| Field | Meaning |
|---|---|
| `version`, `created` | the version these bytes are stored as; `created=false` for a replay |
| `contentHash` | SHA-256 of the body, lower-case hex |
| `anchorKey` | `DOC:<docId>:v<version>` |
| `anchorStatus` | `PENDING` (ledger not reached yet, retried in the background), `SUBMITTED` (the ledger accepted it; its own outbox delivers it to the chain), `REJECTED` (the ledger refused it for good, `anchorError` says why, e.g. `LEDGER.HASH_CONFLICT`) |

Rules (ADR-0015):

- Idempotency key = (docId, SHA-256 of the body). The same bytes again return the stored version, whatever
  the title says, and do not anchor again. Different bytes become the next version number. Importing an
  older content again returns that older version; "reverting" is not a new version in T203.
- The import does not need the ledger: if it is down the version is stored as `PENDING`, the request still
  answers 201, and the dispatcher retries with exponential backoff (2 s doubling to 5 min).
- The import needs S3: if it is down the answer is 503 `KNOWLEDGE.STORAGE_UNAVAILABLE` and nothing is stored.
- Verification needs both; an outage answers 503, never a guess.

## Search (T205, ADR-0007)

`POST /api/knowledge/search` with a JSON body:

| Field | Meaning |
|---|---|
| `query` | the question, 1 to 500 characters |
| `topK` | results wanted, default 5, at most 20 |
| `docType` | optional `CONTRACT`, `POLICY` or `OTHER` |
| `docIds` | optional, at most 20 document ids |
| `debug` | optional `true`: also return `debug` with every route's candidates (T209) |

```bash
curl -s localhost:8083/api/knowledge/search -H 'Content-Type: application/json' \
  -d '{"query":"芒果合同的付款账期是多少","topK":3,"docType":"CONTRACT"}'
```

1. The query is embedded (`ModelClient.embed`) and searched in Milvus, while Elasticsearch runs BM25 over
   text, section, title and the document opening (`context`, T209; title and context weighted 0.5); 30
   candidates each, in parallel. Chunk vectors embed "title / section", the document opening and the text.
2. Reciprocal Rank Fusion, `1/(60 + rank)` per list, merged by chunk id; ties by best single rank, then id.
3. Version fence: only chunks of the version the database marks `INDEXED` survive (`staleDropped` counts the
   rest, the ADR-0016 leftover case).
4. The best 20 are reranked by `ModelClient.rerank` (Qwen `qwen3-rerank`) on "title / section + text"; in
   parallel the documents they come from are reranked once each on "title + opening" (who the document is
   about). Order: chunk score + `rerank.document-weight` (0.5) × document score (two-level rerank, T209,
   ADR-0019); the best `topK` are returned.

The answer has `hits` (each with `rank`, `chunkId`, `docId`, `version`, `seq`, `docType`, `title`, `section`,
`text`, `startOffset`/`endOffset` into the original, `contentHash`, `rrfScore`, `rerankScore` (the chunk's own),
`documentScore`, `vectorRank`, `keywordRank`), `reranked`, `degraded`, `staleDropped` and, with `debug: true`,
`debug` (`vector` and `keyword`: each route's candidates with `rank`, `chunkId`, `score`; `fused`: RRF score,
route ranks, `stale`; `reranked`: the window with `chunkScore`, `documentScore`, `combined`). Degradation, never silent:

| Failure | Effect |
|---|---|
| the primary embedding model fails or is slower than `backup-after`, and a backup model is configured (ADR-0047) | the query is embedded by the backup model and searched in its own collection; `degraded` has `{stage: VECTOR_PRIMARY, ...}` |
| no model key, model or Milvus down, vector side slower than `vector-timeout` | BM25 only; `degraded` has `{stage: VECTOR, reason: MODEL_NOT_CONFIGURED \| MODEL_UNAVAILABLE \| MILVUS_UNAVAILABLE \| TIMEOUT ...}` |
| llm-gateway let a chat model score instead (ADR-0047) | reranked by those scores, the refusal threshold is skipped; `degraded` has `{stage: RERANK_PRIMARY, reason: SCORED_BY_DEEPSEEK}`. When only the document scores came from it: `DOCUMENT_RERANK` with the same reason, and the threshold stays |
| rerank fails or no key | RRF order, `reranked=false`, `degraded` has `{stage: RERANK, ...}` |
| document rerank fails or is slower than `vector-timeout` | chunk scores alone, `documentScore` null, `degraded` has `{stage: DOCUMENT_RERANK, ...}` |
| Elasticsearch down | 503 `KNOWLEDGE.SEARCH_UNAVAILABLE` (the chunk text lives only there) |

Read-only and idempotent. The query text is never logged, only its length.

## Answers (T206, ADR-0018)

`POST /api/knowledge/answer` with `question` (1 to 500 characters) and optional `docType`, `docIds`:

```bash
curl -s localhost:8083/api/knowledge/answer -H 'Content-Type: application/json' \
  -d '{"question":"冷链水果采购合同（芒果，第 1 号）的单价是多少？"}'
```

1. Search (above) for the best 8 passages (`trustscf.knowledge.answer.passages`).
2. Refuse with `NO_EVIDENCE`, without the chat model, when nothing is found or the best rerank score is below
   `min-rerank-score` (0.3; skipped when the search was not reranked).
3. Verify each document version once, in parallel: the original is read from S3, hashed and compared with
   the chain (`DocumentVerifier`), and every passage must be exactly the original's text at its offsets
   with the same `contentHash`; its section is recomputed from the original (`MarkdownChunker.sectionPath`)
   and its title read from the registry, and both must match the index. Changed (`DOCUMENT_TAMPERED`), missing (`ORIGINAL_MISSING`) or mismatching
   (`PASSAGE_MISMATCH`) versions are left out and listed in `warnings`; versions not on chain yet are used
   and their citations say `NOT_ANCHORED`. Nothing left: refusal `EVIDENCE_REJECTED`.
4. `ModelClient.chat` (temperature 0) answers from the numbered passages only, citing them as `[n]`, or
   outputs `NO_ANSWER` (refusal `MODEL_DECLINED`). When the passages answer only part of the question, it answers
   that part and adds an uncited sentence "资料中没有……" on what is missing (T623); that sentence alone, without any
   cited part, is also `MODEL_DECLINED`. Conflicting passages are not a reason to refuse: each
   claim is stated with its source and its own citation, and comparisons cite every side (T209, ADR-0019).
   An answer without a valid citation is refused
   (`NO_CITATION`); unknown numbers are removed (`UNKNOWN_CITATION`). Citations are renumbered 1..m.

The answer has `answered`, `answer`, `refusalReason`, `citations` (`number`, `chunkId`, `docId`, `version`,
`title`, `section`, `text`, `startOffset`/`endOffset`, `contentHash`, `verification`), `warnings`, `reranked`
and `degraded`. Ledger or S3 down: 503 `KNOWLEDGE.LEDGER_UNAVAILABLE` / `STORAGE_UNAVAILABLE`; chat model
down: 503 `KNOWLEDGE.ANSWER_UNAVAILABLE`; Elasticsearch down: 503 as for search. Read-only; question and
answer text are never logged.

### Streaming (T622, ADR-0046)

`POST /api/knowledge/answer/stream` takes the same body and answers with server-sent events:

| Event | Data |
|---|---|
| `delta` | `{"text"}`, the next piece of the answer, already renumbered. The first one comes with the first valid citation |
| `result` | The same object as above. Last event; it replaces the pieces, and may be a refusal |
| `error` | `status`, `title`, `detail`, `code`, `requestId`. Last event when the model fails midway; discard the pieces |

Whatever fails before the first event is an ordinary 400 or 503. A stream that ends without `result` or `error`
was cut off. When the caller disconnects, the model call is given up.

## Chunking and indexing (T204, ADR-0016)

Every stored version is picked up by a background indexer (its row in `kn_index_state` is the outbox entry,
claimed with a lease, retried with exponential backoff):

1. Skipped as `SUPERSEDED` (removing anything it wrote before) if a newer version is already `INDEXED`.
2. The original is read from S3 and its SHA-256 checked against the recorded hash; missing or altered
   originals end as `FAILED` (`ORIGINAL_MISSING` / `CONTENT_MISMATCH`) and are never indexed.
3. Markdown headings open sections; paragraphs are packed into chunks of at most 500 characters, long ones
   split after sentence ends, with an 80-character overlap inside a section. `text` is exactly
   `original.substring(startOffset, endOffset)`.
4. Per slice of 20 chunks: `ModelClient.embed` (title / heading path + text, 1024 dimensions), then both
   stores, keyed by `chunkId = <docId>:v<version>:<seq>` (Milvus upsert, ES `_id`), then the lease (claimed
   under a random token) is renewed. An indexer that lost its lease stops without deleting anything. Every write
   holds a shared lock on the index generation and is refused once it is being dropped (ADR-0041).
5. Publishing, under a row lock on all versions of the document: if a newer version got `INDEXED` meanwhile,
   this version's chunks are deleted and it is `SUPERSEDED`; otherwise left-over chunks of this version and
   all chunks of older versions are deleted, the version becomes `INDEXED` and older `INDEXED` ones
   `SUPERSEDED`. A document keeps its last indexed version searchable until a newer one is fully written.

| Store | Name | Content |
|---|---|---|
| Milvus | `<env>_trustscf_kn_chunks_<dimensions>` | `chunk_id` (PK), `doc_id`, `version`, `seq`, `doc_type`, `vector` (HNSW, COSINE, consistency Strong) |
| Elasticsearch | `<env>-trustscf-kn-chunks` | ids, `title`, `section`, `text` (all `cjk` analyzer), `content_hash`, offsets |

Model, Milvus, Elasticsearch or S3 outages (and a missing model key) keep the version `PENDING` with
`error` set (`MODEL_UNAVAILABLE`, `MODEL_NOT_CONFIGURED`, `MILVUS_UNAVAILABLE`, ...) until they recover;
imports are never refused because of them.

### Rebuilding the index (T617, ADR-0041)

An index generation is one Milvus collection plus one Elasticsearch index, with the rules version
(`IndexRules.VERSION`) and settings it was built with. The names above belong to generation 1; later ones
append `_g<n>` / `-g<n>`. Searches use the one `ACTIVE` generation; the indexer also keeps one `STANDBY`
complete, so switching and rolling back lose nothing. A generation keeps its own chunk settings and vector size:
changing the configuration has no effect on searches until the index is rebuilt.

| Method and path (OPERATOR role) | Purpose |
|---|---|
| `GET /api/knowledge/ops/index` | Generations, their settings and progress; `upToDate` |
| `POST /api/knowledge/ops/index/rebuild` | Build a standby with the current rules and settings, or resume it |
| `POST /api/knowledge/ops/index/generations/{n}/activate` | Switch searches to it (also the rollback); 409 while it lacks a document |
| `DELETE /api/knowledge/ops/index/generations/{n}` | Drop the standby |

`make index-rebuild` drives them, see `docs/knowledge/index-rebuild.md`. When you change what is written to the
stores, raise `IndexRules.VERSION`; `IndexRulesTest` fails until you do.

## Configuration

| Setting | Source |
|---|---|
| `SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD` | database `trustscf_knowledge`, account `trustscf_knowledge` (`deploy/compose/mysql/init/02-service-accounts.sh`, password `MYSQL_KNOWLEDGE_PASSWORD`) |
| `TRUSTSCF_KNOWLEDGE_LEDGER_BASE_URL` | ledger base URL, e.g. `http://ledger:8080`; required |
| `S3_ENDPOINT`, `S3_REGION`, `S3_ACCESS_KEY`, `S3_SECRET_KEY` | SeaweedFS S3 gateway; the same variables as flink-jobs. Endpoint and both keys are required |
| `TRUSTSCF_KNOWLEDGE_S3_BUCKET` | default `trustscf-knowledge`, created on first write |
| `trustscf.knowledge.max-document-size` | default `1MB` |
| `trustscf.knowledge.anchoring.*` | `enabled`, `poll-interval` (2s), `batch-size` (20), `lease` (30s), `initial-backoff` (2s), `max-backoff` (5m) |
| `MILVUS_URL`, `MILVUS_TOKEN` | Milvus RESTful API, e.g. `http://milvus:19530`; required. Token only when Milvus authentication is on |
| `ELASTICSEARCH_URL`, `ELASTICSEARCH_USERNAME`, `ELASTIC_PASSWORD` | e.g. `http://elasticsearch:9200`, user `elastic` (default); URL required |
| `TRUSTSCF_DASHSCOPE_API_KEY` | embedding model key (ADR-0014); without it versions wait as `PENDING` / `MODEL_NOT_CONFIGURED` |
| `TRUSTSCF_ENV` | prefix of the index and collection names, default `dev` |
| `trustscf.knowledge.search.*` | `candidates` (30), `rrf-k` (60), `default-top-k` (5), `max-top-k` (20), `max-query-chars` (500), `vector-timeout` (10s), `backup-after` (3s), `rerank.enabled` (true), `rerank.candidates` (20) |
| `trustscf.knowledge.index.*` (chunk settings and dimensions apply from the next rebuild on) | `chunking.max-chars` (500), `chunking.overlap-chars` (80), `chunking.lead-chars` (200, document opening attached to every chunk for retrieval, ADR-0019; 0 turns it off), `embedding.dimensions` (1024), `embedding.slice-size` (20), `embedding.model` (`qwen/text-embedding-v4`), `embedding.backup-model` (`TRUSTSCF_KNOWLEDGE_EMBEDDING_BACKUP_MODEL`, none), `embedding.pause-after-failure` (30s), `dispatch.enabled`, `dispatch.poll-interval` (2s), `dispatch.batch-size` (5), `dispatch.lease` (5m), `dispatch.initial-backoff` (2s), `dispatch.max-backoff` (5m), `drop-grace` (2m, how long a dropped index stays for searches still using it) |

Readiness checks the database only: a ledger outage leaves versions `PENDING`, an S3 outage fails single calls,
and model, Milvus or Elasticsearch outages leave versions index `PENDING`.

## Run and test

```bash
SERVER_PORT=8083 make dev-run S=knowledge                    # throwaway MySQL, SeaweedFS, Milvus, ES; fake ledger
                                                              # and, without TRUSTSCF_DASHSCOPE_API_KEY, fake embeddings
make doc-datagen ARGS="--knowledge-url http://localhost:8083"  # import synthetic documents
make test-integration                                         # KnowledgeIT, IndexIT, SearchIT, AnswerIT, IndexRebuildIT, IndexStateMigrationIT: + Milvus 2.6.27, ES 9.5.7
```

Cloud sessions or remote hosts only, never a laptop (AGENTS.md 5.1); see `docs/cloud-debugging.md`.
