# knowledge

Document store for the P2 question answering (US-4). T203 covers import only: each version's original goes
to S3 (SeaweedFS), its SHA-256 is anchored through the ledger under `DOC:<docId>:v<version>`, and a version
can be verified against the chain at any time. Chunking and indexing (T204), retrieval (T205) and answers
(T206) build on it. Design: ADR-0015.

## API

All under `/api/knowledge/documents`; errors use the common-web format (RFC 9457 + `code` + `requestId`).

| Method and path | Purpose |
|---|---|
| `POST /{docId}/versions?title=...&type=CONTRACT\|POLICY\|OTHER` | Import. The body is the original itself: `Content-Type: text/markdown` or `text/plain`, UTF-8, at most `max-document-size` (1 MB). 201 with the new version, 200 with the existing one when these bytes were imported before. |
| `GET /{docId}` | Every version, oldest first, and the latest version number |
| `GET /{docId}/versions/{v}` | One version's metadata and anchor state |
| `GET /{docId}/versions/{v}/content` | The original, byte for byte; header `X-Content-SHA256` is the recorded hash |
| `GET /{docId}/versions/{v}/verification` | Re-hash the original from S3 and compare with the chain: `MATCH`, `MISMATCH`, `NOT_ANCHORED` or `ORIGINAL_MISSING` |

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

## Configuration

| Setting | Source |
|---|---|
| `SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD` | database `trustscf_knowledge`, account `trustscf_knowledge` (`deploy/compose/mysql/init/02-service-accounts.sh`, password `MYSQL_KNOWLEDGE_PASSWORD`) |
| `TRUSTSCF_KNOWLEDGE_LEDGER_BASE_URL` | ledger base URL, e.g. `http://ledger:8080`; required |
| `S3_ENDPOINT`, `S3_REGION`, `S3_ACCESS_KEY`, `S3_SECRET_KEY` | SeaweedFS S3 gateway; the same variables as flink-jobs. Endpoint and both keys are required |
| `TRUSTSCF_KNOWLEDGE_S3_BUCKET` | default `trustscf-knowledge`, created on first write |
| `trustscf.knowledge.max-document-size` | default `1MB` |
| `trustscf.knowledge.anchoring.*` | `enabled`, `poll-interval` (2s), `batch-size` (20), `lease` (30s), `initial-backoff` (2s), `max-backoff` (5m) |

Readiness checks the database only: a ledger outage leaves versions `PENDING`, an S3 outage fails single calls.

## Run and test

```bash
SERVER_PORT=8083 make dev-run S=knowledge                    # throwaway MySQL + SeaweedFS + fake ledger
make doc-datagen ARGS="--knowledge-url http://localhost:8083"  # import synthetic documents
make test-integration                                         # KnowledgeIT: MySQL 8.4 + SeaweedFS 4.57
```

Cloud sessions or remote hosts only, never a laptop (AGENTS.md 5.1); see `docs/cloud-debugging.md`.
