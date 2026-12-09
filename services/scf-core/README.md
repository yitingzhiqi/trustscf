# scf-core

Orders, goods receipts and receivables with their state machines (T105); financing follows in T106.
Every receivable state change is written to a local outbox in the same transaction and delivered to
the ledger service afterwards, so a ledger outage never fails a business request
([ADR-0006](../../docs/adr/0006-scf-core-idempotency-and-concurrency.md)).

## Run

| Where | How |
|---|---|
| Cloud session / CI | `make dev-run S=scf-core`: throwaway MySQL (Testcontainers); without `TRUSTSCF_SCF_LEDGER_BASE_URL` an in-process fake ledger answers |
| dev-aws | `SPRING_DATASOURCE_URL=... TRUSTSCF_SCF_LEDGER_BASE_URL=http://ledger:8080 java -jar scf-core.jar` |

| Variable | Meaning |
|---|---|
| `SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD` | database `trustscf_scf_core`, account `trustscf_scf_core` (`deploy/compose/mysql/init/02-service-accounts.sh`, password `MYSQL_SCF_CORE_PASSWORD`) |
| `TRUSTSCF_SCF_LEDGER_BASE_URL` | ledger service base URL; required, startup fails without it |
| `TRUSTSCF_SCF_OUTBOX_*` | delivery settings, see `ScfProperties.Outbox` (defaults: poll 1 s, 2 s doubling to 5 min, no attempt limit, 60 s lease) |

## HTTP API

Errors use the common format (RFC 9457 + `code` + `requestId`, ADR-005). Ids are strings (64-bit
snowflake numbers would lose precision in JavaScript). Party ids and SKUs are generated ids
(`[A-Za-z0-9][A-Za-z0-9:._-]*`), never names.

**Every command (POST) needs `Idempotency-Key: <request id>`** (1-128 visible ASCII characters).
Sending the same request again returns the same result with `Idempotent-Replayed: true` and changes
nothing; the same key for another command or payload is `409 SCF.REQUEST_ID_CONFLICT`.

| Method and path | Does | Success |
|---|---|---|
| `POST /api/scf/orders` | Place an order: `{"buyerId","supplierId","sku","quantity","unitPrice","currency"?="CNY","paymentTermDays"?=90}` | 201 order (200 on replay) |
| `GET /api/scf/orders/{id}` | Read an order | 200 |
| `POST /api/scf/orders/{id}/shipment` | PLACED → SHIPPED | 200 order |
| `POST /api/scf/orders/{id}/receipt` | Goods received `{"receivedQuantity"}`: SHIPPED → RECEIVED, creates the goods receipt and the receivable (CREATED, amount = received × unit price, due = today + payment term) | 200 receipt with receivable |
| `GET /api/scf/orders/{id}/receipt` | Read the receipt and its receivable | 200 |
| `POST /api/scf/orders/{id}/cancellation` | PLACED or SHIPPED → CANCELLED | 200 order |
| `GET /api/scf/receivables/{id}` | Read a receivable | 200 |
| `POST /api/scf/receivables/{id}/confirmation` | The debtor confirms (确权): CREATED → CONFIRMED | 200 receivable |
| `POST /api/scf/receivables/{id}/cancellation` | CREATED or CONFIRMED → CANCELLED | 200 receivable |

| Error code | Status | Meaning |
|---|---|---|
| `SCF.ILLEGAL_TRANSITION` | 409 | not allowed from the current state |
| `SCF.CONCURRENT_UPDATE` | 409 | another request changed the record first (optimistic lock); reload and retry |
| `SCF.REQUEST_ID_CONFLICT` | 409 | request id already used for another command or payload |
| `SCF.INVALID_QUANTITY` | 400 | received quantity outside 1..ordered |
| `SCF.AMOUNT_OUT_OF_RANGE` | 400 | quantity × unit price above 9999999999999999.99 (the amount columns are DECIMAL(18,2)) |
| `SCF.ORDER_NOT_FOUND`, `SCF.RECEIVABLE_NOT_FOUND` | 404 | |
| `COMMON.IDEMPOTENCY_KEY_MISSING` | 400 | request id malformed (`COMMON.BAD_REQUEST` when the header is absent) |

## To the ledger

Each receivable state change becomes a `ledger_outbox` row (`business_key` = receivable number
`RCV-<id>`, ledger states `from`/`to`, the first one `NONE → CREATED`). A background job sends it to
`POST /api/ledger/state-changes` with request id `scf-core-outbox-<row id>`, one key at a time in row
order. `DELIVERED` means the ledger stored it (the ledger then takes it to the chain); `FAILED` means
the ledger refused it for a business reason and needs a person; anything else stays `PENDING` and is
retried with backoff until the ledger takes it.
