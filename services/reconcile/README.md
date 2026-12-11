# reconcile

Four-way reconciliation of orders, goods receipts, invoices and payments per batch, with arbitration
of disputed documents against their on-chain hashes (T107,
[ADR-0013](../../docs/adr/0013-reconcile-matching-and-arbitration.md)). Matching rules, the hashing
rule and verdicts: [docs/reconcile/matching-rules.md](../../docs/reconcile/matching-rules.md).

## Run

| Where | How |
|---|---|
| Cloud session / CI | `make dev-run S=reconcile`: throwaway MySQL (Testcontainers); without `TRUSTSCF_RECONCILE_LEDGER_BASE_URL` an in-process fake ledger answers (its URL is printed, so `make recon-datagen` can anchor into it) |
| dev-aws | `SPRING_DATASOURCE_URL=... TRUSTSCF_RECONCILE_LEDGER_BASE_URL=http://ledger:8080 java -jar reconcile.jar` |

| Variable | Meaning |
|---|---|
| `SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD` | database `trustscf_reconcile`, account `trustscf_reconcile` (`deploy/compose/mysql/init/02-service-accounts.sh`, password `MYSQL_RECONCILE_PASSWORD`) |
| `TRUSTSCF_RECONCILE_LEDGER_BASE_URL` | ledger service base URL; required, startup fails without it. Only arbitration calls it |
| `SPRING_KAFKA_BOOTSTRAP_SERVERS` | Kafka with scf-core's order events (T111) |
| `TRUSTSCF_ENV` | topic prefix and consumer group (default `dev`: reads `dev.trustscf.scf.order-events` as group `dev.reconcile`) |
| `TRUSTSCF_RECONCILE_SCF_EVENTS_ENABLED` | `false` turns the event consumer off (default `true`) |

## HTTP API

Errors use the common format (RFC 9457 + `code` + `requestId`, ADR-005). No `Idempotency-Key`
header: every write is idempotent by its natural key (ADR-0013).

| Method and path | Does | Success |
|---|---|---|
| `POST /api/reconcile/batches/{batch}/documents` | Store documents `{"documents":[{"docType","docNo","sourceParty","orderNo"?,"invoiceNo"?,"quantity"?,"amount"?,"currency"?,"issuedOn"?}]}` (1-500). The hash is computed here | 201 when anything new was stored, else 200; each item has `created`, `businessKey`, `contentHash` |
| `GET /api/reconcile/batches/{batch}/documents` | Every stored version | 200 |
| `POST /api/reconcile/batches/{batch}/runs` | Reconcile the batch | 201 new run; 200 with `replayed: true` when the input is unchanged |
| `GET /api/reconcile/batches/{batch}/runs/latest`, `GET /api/reconcile/runs/{id}` | A run with its discrepancies (type, documents with source party, `quantityDiff`, `amountDiff`) | 200 |
| `GET /api/reconcile/discrepancies/{id}/arbitration` | Check every document of one discrepancy against the chain | 200 `{verdict: TAMPERED/AUTHENTIC/UNDECIDABLE, documents:[{status: MATCH/MISMATCH/NOT_ANCHORED, ...}]}` |
| `GET /api/reconcile/batches/{batch}/documents/{type}/{docNo}/arbitration` | Same, for every version of one document number | 200 |

| Code | HTTP | When |
|---|---|---|
| `COMMON.VALIDATION_FAILED` | 400 | A field breaks the rules of its document type, or a bad identifier |
| `RECON.BATCH_NOT_FOUND` | 404 | Running a batch without documents |
| `RECON.RUN_NOT_FOUND`, `RECON.DISCREPANCY_NOT_FOUND`, `RECON.DOCUMENT_NOT_FOUND` | 404 | Unknown id |
| `RECON.LEDGER_UNAVAILABLE` | 503 | Arbitration could not ask the ledger; retry later |

Gateway: external callers reach this service as `/api/reconcile/**` through gateway-edge (ADR-0010).

## From scf-core's events (T111)

ORDER and RECEIPT documents of orders that carry a batch number arrive by themselves: the consumer
`ScfOrderEventListener` maps `ORDER_PLACED` and `GOODS_RECEIVED` with `OrderEventDocuments` (shared with
scf-core, which anchored the same documents) and stores them like a submission. Invoices and payments are
still pushed by their parties through the API above. Redelivered events find their document already
stored; a record that is not valid JSON or breaks the document rules is logged and skipped; a database
error is retried with backoff (1 s doubling to 1 min) and holds the partition until it succeeds. See the
ADR-0013 addendum.

