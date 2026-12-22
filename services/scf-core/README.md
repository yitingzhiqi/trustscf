# scf-core

Orders, goods receipts, receivables and financing with their state machines (T105, T106).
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
| `SPRING_KAFKA_BOOTSTRAP_SERVERS` | Kafka for the business events (T111). Not a readiness dependency: events wait in `event_outbox` |
| `TRUSTSCF_ENV` | topic prefix (default `dev`): `dev.trustscf.scf.order-events`, `dev.trustscf.scf.receivable-state-changed` |
| `TRUSTSCF_SCF_EVENTS_*` | publishing settings, see `ScfProperties.Events` (defaults: poll 1 s, send timeout 15 s, 2 s doubling to 5 min). scf-core creates a missing topic with the broker's default partition count and never changes the count of an existing one |
| `TRUSTSCF_SCF_OUTBOX_*` | delivery settings, see `ScfProperties.Outbox` (defaults: poll 1 s, 2 s doubling to 5 min, no attempt limit, 60 s lease) |
| `TRUSTSCF_SCF_FINANCING_OPERATOR_TOKEN` | Dedicated operator secret of at least 32 bytes. An empty value disables confirmation. Keep it with human operators and supply it over a private HTTPS connection or SSH tunnel. |
| `trustscf.scf.financing.confirmation-ttl` | Time to confirm a prepared disbursement (default 5 minutes) |

## HTTP API

Errors use the common format (RFC 9457 + `code` + `requestId`, ADR-005). Ids are strings (64-bit
snowflake numbers would lose precision in JavaScript). Party ids and SKUs are generated ids
(`[A-Za-z0-9][A-Za-z0-9:._-]*`), never names.

### Who may call what (T112)

Every public request carries the caller gateway-edge verified from the JWT
([ADR-0010](../../docs/adr/0010-gateway-edge-auth-and-rate-limit.md)): `X-Caller-Id` (the `sub`) and
`X-Caller-Roles` (the `roles` claim, comma-separated). scf-core is not reachable from outside, so it trusts
these headers; a missing or malformed caller id is `401 COMMON.UNAUTHORIZED`, a caller who may not act is
`403 COMMON.FORBIDDEN`. The check runs before the idempotency log, so another caller replaying your
`Idempotency-Key` gets 403, never your stored answer. Unknown role names are ignored.

| Role | May |
|---|---|
| `BUYER` (as the order's `buyerId` / receivable's `debtorId`) | place orders in its own name, record receipt, confirm (确权) its receivables, cancel its orders, read its records |
| `SUPPLIER` (as `supplierId` / `creditorId`) | ship, cancel its orders and receivables, apply for financing, read its records |
| `FUNDER` | approve, reject, prepare disbursement of and settle any financing; read everything |
| `RISK_AGENT` | read everything, change nothing |
| `OPERATOR` | list, replay and discard failed outbox messages (T615); no access to business records |

A party role alone is not enough: the caller id must also be the party named on the record. Unknown
records are 404 before the check. The internal disbursement confirmation keeps its operator token and
needs no caller headers (the gateway never forwards `/internal/**`).

**Every business command (POST) needs `Idempotency-Key: <request id>`** (1-128 visible ASCII characters).
Sending the same request again returns the same result with `Idempotent-Replayed: true` and changes
nothing; the same key for another command or payload is `409 SCF.REQUEST_ID_CONFLICT`.

| Method and path | Does | Success |
|---|---|---|
| `POST /api/scf/orders` | Place an order: `{"buyerId","supplierId","sku","quantity","unitPrice","currency"?="CNY","paymentTermDays"?=90,"batchNo"?}`. `batchNo` is the shipment's IoT batch and reconciliation batch, `[A-Za-z0-9][A-Za-z0-9_-]{0,39}` (T111) | 201 order (200 on replay) |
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
| `COMMON.UNAUTHORIZED` | 401 | no valid `X-Caller-Id` (the request did not come through the gateway) |
| `COMMON.FORBIDDEN` | 403 | the caller's id or roles do not allow this action on this record |
| `COMMON.IDEMPOTENCY_KEY_MISSING` | 400 | request id malformed (`COMMON.BAD_REQUEST` when the header is absent) |

### Financing

Use `F = /api/scf/receivables/{receivableId}/financings` in the paths below. The application reference
identifies one business application per receivable. Reuse its original idempotency key for retries.
Amounts use the receivable currency. Each successful application reserves credit, and rejection releases
the reservation. Settled principal still counts toward the receivable's lifetime limit. A receivable
closes once at least one financing has been disbursed and all financings have settled or been rejected.

| Method and path | Does | Success |
|---|---|---|
| `POST F` | Submit `{"applicationRef","amount"}` for a confirmed receivable with available credit | 201 financing (200 on replay) |
| `GET F/{id}` | Read the financing, including its amount and status | 200 financing |
| `POST F/{id}/approval` | REQUESTED → APPROVED | 200 financing |
| `POST F/{id}/rejection` | Reject a requested, approved or pending financing and release its reservation | 200 financing |
| `POST F/{id}/disbursement-preparation` | Prepare an approved financing for confirmation, or replace an expired preparation with a new idempotency key | 201 preparation (200 on replay), with `id`, `financingId` and `expiresAt` |
| `POST /api/scf/internal/receivables/{receivableId}/financings/{id}/disbursement-confirmation` | An operator verifies the financing and submits `{"confirmationId":"<preparation id>"}` with the operator token as a Bearer credential before the deadline | 200 financing (DISBURSED) |
| `POST F/{id}/settlement` | DISBURSED → SETTLED | 200 financing |

| Error code | Status | Meaning |
|---|---|---|
| `SCF.FINANCING_NOT_FOUND` | 404 | Financing does not belong to the given receivable or does not exist |
| `SCF.INVALID_FINANCING_AMOUNT` | 400 | Amount must be positive and within the supported precision |
| `SCF.INSUFFICIENT_FINANCING_CREDIT` | 409 | Amount exceeds the receivable's remaining credit |
| `SCF.DUPLICATE_FINANCING_APPLICATION` | 409 | Application reference already used on this receivable with another request key |
| `SCF.DISBURSEMENT_CONFIRMATION_REQUIRED` | 409 | A pending preparation must exist and match the submitted confirmation id |
| `SCF.DISBURSEMENT_CONFIRMATION_PENDING` | 409 | Current preparation has time remaining |
| `SCF.DISBURSEMENT_CONFIRMATION_EXPIRED` | 409 | Deadline reached. Prepare again with a fresh idempotency key or reject to release credit. |
| `COMMON.FORBIDDEN` | 403 | Operator credential is missing or invalid, or confirmation is disabled |

## To the ledger

Each receivable state change becomes a `ledger_outbox` row (`business_key` = receivable number
`RCV-<id>`, ledger states `from`/`to`, the first one `NONE → CREATED`). A background job sends it to
`POST /api/ledger/state-changes` with request id `scf-core-outbox-<row id>`, one key at a time in row
order. `DELIVERED` means the ledger stored it (the ledger then takes it to the chain); `FAILED` means
the ledger refused it for a business reason and needs an operator; anything else stays `PENDING` and is
retried with backoff until the ledger takes it.

Operators handle `FAILED` rows through gateway-edge with the `OPERATOR` role. Steps to follow:
[failed-messages.md](../../docs/observability/failed-messages.md); reasons:
[ADR-0039](../../docs/adr/0039-failed-message-operations.md).

| Method and path | Use |
|---|---|
| `GET /api/scf/ops/outbox?status=FAILED&afterId=0&limit=50` | what waits for a person (these are the defaults) |
| `GET /api/scf/ops/outbox/{id}` | one row, its last error and every operator action |
| `POST /api/scf/ops/outbox/{id}/replay` | queue it again under its original request id. A state change is refused once a later one of the key was delivered or waits; `PENDING` is a no-op; otherwise 409 `SCF.OUTBOX_MESSAGE_NOT_REPLAYABLE` |
| `POST /api/scf/ops/outbox/{id}/discard` | give it up for good (`DISCARDED`): `{"reason"}`. Again on a discarded one is a no-op; otherwise 409 `SCF.OUTBOX_MESSAGE_NOT_DISCARDABLE` |

These two POSTs are idempotent by row and take no `Idempotency-Key`.

The financing API returns `FIN-<id>` as `financingNo`. Disbursement and settlement enqueue distinct
anchors under `FIN-<id>:DISBURSED` and `FIN-<id>:SETTLED`. The dispatcher sends the business key and
SHA-256 to `POST /api/ledger/anchors`, retrying each event independently by key and hash. The outbox
retains the canonical event in `anchor_payload` for digest verification. ADR-0006 specifies the
canonical format.

## Business events (T111)

Every order and receivable change also becomes a Kafka event, written to `event_outbox` in the same
transaction and published afterwards by a background job (same lease protocol as the ledger outbox), so a
Kafka outage never fails a request. Payloads and topic names live in `services/scf-core-api`.

| Topic (`<env>.` in front) | Key | Events |
|---|---|---|
| `trustscf.scf.order-events` | order number | `ORDER_PLACED`, `ORDER_SHIPPED`, `GOODS_RECEIVED` (with the receipt and its receivable), `ORDER_CANCELLED`; each repeats the whole order |
| `trustscf.scf.receivable-state-changed` | receivable number | every receivable state change, `fromStatus` null on creation; carries the order number and batch |

Delivery is at least once and in order per key: a row waits while an earlier row of the same key is still
pending. Every event has an `eventId` (in the JSON and as the `eventId` header); consumers deduplicate by it
or, like reconcile, by content.

For an order with a `batchNo`, scf-core is the source party of two reconciliation documents and anchors
them in the same transaction (ADR-0013 addendum): the ORDER on placement and the RECEIPT `GR-<receipt id>`
on receipt, under `recon:<batch>:<type>:<docNo>`. reconcile builds the same documents from the events with
the shared `OrderEventDocuments`, so their hashes match what is on chain.

