# ledger service

LedgerService ([ADR-0002](../../docs/adr/0002-ledger-service-and-fisco-bcos.md)) behind an HTTP API,
with a local message table so that a chain outage never fails a caller (T102).
Contract types live in [`ledger-api`](../ledger-api); callers depend on that module only (ADR-005).

## Run

| Where | How |
|---|---|
| Cloud session / CI | `make dev-run S=ledger`: throwaway MySQL (Testcontainers) and the in-memory chain |
| dev-aws, real chain | `TRUSTSCF_LEDGER_CHAIN_MODE=FISCO FISCO_CONFIG=... TRUSTSCF_LEDGER_CONTRACT_ADDRESS=0x... java -jar ledger.jar` |

Configuration (environment variables, nothing is hard-coded):

| Variable | Meaning |
|---|---|
| `SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD` | database `trustscf_ledger`, account `trustscf_ledger` (see `deploy/compose/mysql/init/02-service-accounts.sh`) |
| `TRUSTSCF_LEDGER_CHAIN_MODE` | `FISCO` or `IN_MEMORY`; required, no default |
| `FISCO_CONFIG`, `FISCO_GROUP` | SDK `config.toml` (its `[account]` owns the contract and must name a fixed key with `accountFilePath`, a PKCS#8 PEM; without it the SDK makes a random key per start and every write is rejected as "caller is not the owner", see ADR-0002) and group, default `group0` |
| `TRUSTSCF_LEDGER_CONTRACT_ADDRESS` | deployed `TrustLedger` contract |
| `TRUSTSCF_LEDGER_DISPATCH_*` | retry settings, see `LedgerProperties.Dispatch` (defaults: 10 attempts, 2 s doubling to 10 min, 60 s lease) |

The SDK needs native access (JEP 472). `java -jar` gets it from the jar manifest
(`Enable-Native-Access: ALL-UNNAMED`); Maven runs pass `--enable-native-access=ALL-UNNAMED`.

## HTTP API

Errors use the common format (RFC 9457 + `code` + `requestId`, ADR-005). Hashes are 64 hex
digits (an optional `0x` is accepted; the all-zero hash is reserved). Business keys and request
ids match `[A-Za-z0-9][A-Za-z0-9:._-]*`, at most 128 characters, and must never contain personal data.

### Writes: accepted into the message table

| Method and path | Body | Idempotent by |
|---|---|---|
| `POST /api/ledger/anchors` | `{"businessKey","hash"}` | business key + hash |
| `POST /api/ledger/state-changes` | `{"businessKey","requestId","from","to"}` | business key + request id |

Answer: a message view (`messageId`, `status`, `attempts`, `nextAttemptAt`, `lastErrorCode`,
`txHash`, `blockNumber`, `applied`, `duplicate`, ...).

| HTTP | When |
|---|---|
| 200 | `status: SUCCEEDED`: on chain. `applied: false` means the chain already held this fact |
| 202 | `status: PENDING` (the chain is down, retried in the background) or `DEAD` (gave up, see below) |
| 400 `COMMON.VALIDATION_FAILED` | malformed key, hash, request id or state |
| 409 `LEDGER.HASH_CONFLICT` | the key is anchored with another hash; a new version needs a new key |
| 409 `LEDGER.STATE_MISMATCH` | compare-and-set failed: the chain is not in state `from` |
| 409 `LEDGER.REQUEST_ID_CONFLICT` | the request id was used for another transition |
| 409 `LEDGER.MESSAGE_DISCARDED` | an operator discarded this message; stop retrying |
| 422 `LEDGER.ILLEGAL_TRANSITION` | `from -> to` is not in the state machine (nothing is stored) |

A repeated request returns the stored message (`duplicate: true`) and never reaches the chain
again; a request the chain rejected answers with the same error every time.

### Reads: straight from the chain

| Method and path | Answer |
|---|---|
| `GET /api/ledger/anchors/{businessKey}/verification?hash=...` | `{"status": "MATCH" \| "MISMATCH" \| "NOT_ANCHORED", "onChainHash"}` |
| `GET /api/ledger/history/{businessKey}` | events oldest first: `kind` (`ANCHOR` / `STATE_CHANGE`), `hash`, `from`, `to`, `blockNumber`, `timestamp` |

503 `LEDGER.CHAIN_UNAVAILABLE` while the chain is down.

### Failed messages: operators

Through gateway-edge, for callers whose JWT carries the `OPERATOR` role (403 otherwise). Steps to follow:
[failed-messages.md](../../docs/observability/failed-messages.md); reasons: [ADR-0039](../../docs/adr/0039-failed-message-operations.md).

| Method and path | Use |
|---|---|
| `GET /api/ledger/ops/messages?status=FAILED&status=DEAD&afterId=0&limit=50` | what waits for a person (these are the defaults) |
| `GET /api/ledger/ops/messages/{id}` | one message, its last error and every operator action |
| `POST /api/ledger/ops/messages/{id}/replay` | queue it again with a fresh attempt budget and try once. `DEAD` always; `FAILED` only after `STATE_MISMATCH` and while no later state change of the key was sent or waits; `PENDING` is a no-op; otherwise 409 `LEDGER.MESSAGE_NOT_REPLAYABLE` |
| `POST /api/ledger/ops/messages/{id}/discard` | give up a `FAILED` or `DEAD` message for good: `{"reason"}`. Again on a discarded one is a no-op; otherwise 409 `LEDGER.MESSAGE_NOT_DISCARDABLE` |

### Internal: other services only

Under `/api/ledger/internal/`, which gateway-edge denies to every external caller (403,
ADR-0010).

| Method and path | Use |
|---|---|
| `GET /api/ledger/internal/messages/{id}` | where one write stands |
| `GET /api/ledger/internal/messages?status=DEAD&limit=50` | messages in one status |

## Message lifecycle

```
            accept (same transaction as the dedup check)
                 │
                 ▼
   ┌──────── PENDING ◄───────────── replay (operator)
   │   claim: attempts+1, lease        ▲
   │             │                     │
   │   receipt ──┴─► SUCCEEDED         │
   │   contract rule says no ─► FAILED ┤ (STATE_MISMATCH only)
   │   chain down / unexpected:        │
   │     attempts < max → backoff, PENDING
   │     attempts = max ──────────► DEAD

   FAILED or DEAD ── discard (operator) ─► DISCARDED (final)
```

State changes of one business key reach the chain in the order they were accepted: a state
change is not sent while an earlier one of the same key is `PENDING` or `DEAD` (the contract
applies them as compare-and-set, so a successor sent first would fail for good). A `DEAD`
predecessor therefore holds its successors until it is replayed or discarded. Anchors are independent.

Business keys, request ids and hashes are compared case-sensitively (the table uses `utf8mb4_bin`),
like the contract: `DOC-A` and `doc-a` are two keys.

Health: readiness includes the database only. The chain is deliberately not a readiness
dependency, because the service must keep accepting writes while it is down.
