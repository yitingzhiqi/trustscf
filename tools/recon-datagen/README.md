# recon-datagen

Synthetic four-way reconciliation documents for T107. All data is generated; nothing comes from a
real company.

Steps, in this order (ADR-0013):

1. Generate `--orders` consistent chains: order `PO-n` (buyer), goods receipt `GR-n` (logistics),
   invoice `INV-n` (seller), payment `PAY-n` (financier). Seeded, so the same options always give the
   same documents.
2. Anchor every original through the ledger (`POST /api/ledger/anchors`, key
   `recon:<batch>:<type>:<docNo>`, canonical hash from `reconcile-api`).
3. Inject differences into a copy, each on a different chain, and print the manifest.
4. Submit the result to reconcile; with `--run`, reconcile it and print the discrepancy list.

```bash
./mvnw -B -ntp -q install -DskipTests -pl tools/recon-datagen -am
make recon-datagen ARGS="--orders 12 --run"                    # one of each difference
make recon-datagen ARGS="--batch BATCH-00001 --inject none --run"  # a clean batch
make recon-datagen ARGS="--inject invoice-amount=2,duplicate-payment --orders 5 --out batch.json"
```

| Option | Default | Meaning |
|---|---|---|
| `--batch` | `BATCH-00000` | batch number |
| `--orders` | 12 | order chains (must be at least the number of injections) |
| `--seed` | 42 | reproducible values |
| `--date` | 2026-12-09 | order date; receipt +2, invoice +3, payment +30 days |
| `--inject` | `all` | `name=count,...`, `all` (one each) or `none` |
| `--ledger-url` | `http://localhost:8080` | `none` skips anchoring (arbitration then says UNDECIDABLE) |
| `--reconcile-url` | `http://localhost:8081` | `none` skips submission |
| `--out` | — | also write documents and manifest as JSON |
| `--run` | off | reconcile afterwards and print the findings |

| Injection | What changes (after anchoring) | Expected discrepancy | Arbitration |
|---|---|---|---|
| `missing-receipt` / `missing-invoice` / `missing-payment` | that document is not submitted | `MISSING_*` (a missing invoice also orphans its payment) | AUTHENTIC |
| `receipt-quantity` | received quantity lowered by 5% | `RECEIPT_QUANTITY_MISMATCH` | TAMPERED, receipt MISMATCH |
| `invoice-quantity` | invoiced quantity +10 | `INVOICE_QUANTITY_MISMATCH` | TAMPERED, invoice MISMATCH |
| `invoice-amount` | invoiced amount +10% | `INVOICE_AMOUNT_MISMATCH` (+ `PAYMENT_AMOUNT_MISMATCH`) | TAMPERED, invoice MISMATCH |
| `payment-amount` | paid amount −5% | `PAYMENT_AMOUNT_MISMATCH` | TAMPERED, payment MISMATCH |
| `duplicate-invoice` / `duplicate-payment` | an extra copy under a new number `-D`, never anchored | `DUPLICATE_*` | UNDECIDABLE |
| `conflicting-version` | an altered copy of the invoice under the same number, next to the original | `CONFLICTING_VERSIONS` | TAMPERED, the original MATCH |

Running the same options again is a no-op everywhere: the ledger sees the same key and hash, reconcile
the same versions, and the run is replayed. Other options for a batch that was already used fail
before anything is submitted (HTTP 409 from the ledger when an original changed, or a refusal when
reconcile already holds a different set of documents for the batch); use a new `--batch`.
