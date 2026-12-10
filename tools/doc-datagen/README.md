# doc-datagen

Synthetic Chinese contracts and policies for the P2 question answering (T203). All data is generated;
company names come from fixed word lists and people appear only as roles.

What it writes to `--out` (default `target/doc-datagen`):

- `<docId>.v<version>.md`: the original, Markdown, UTF-8. Kinds: purchase, factoring and warehousing
  contracts (`--contracts` of each), financing approval, cold-chain and receivable confirmation policies
  (`--policies` of each).
- `manifest.json`: for every version, the facts it states (`key`, Chinese `label`, `value` exactly as
  written, `section`). T207 builds its evaluation questions and expected answers from these.
- `--revise N` adds a version 2 of the first N contracts: one price, rate or limit changes and a revision
  note is appended, so questions can ask about the current terms.

With `--knowledge-url` every version is imported through `POST /api/knowledge/documents/{docId}/versions`
(original to S3, hash anchored through the ledger as `DOC:<docId>:v<version>`). Running it again with the
same options is a replay: knowledge answers with the stored versions and anchors nothing twice.

```bash
./mvnw -B -ntp -q install -DskipTests -pl tools/doc-datagen -am
make doc-datagen                                                        # files only
make doc-datagen ARGS="--contracts 5 --policies 2 --revise 3 --knowledge-url http://localhost:8083"
```

| Option | Default | Meaning |
|---|---|---|
| `--contracts` | 2 | documents per contract kind, 0..1000 |
| `--policies` | 1 | documents per policy kind, 0..100 |
| `--revise` | 1 | contracts that also get a version 2 |
| `--seed` | 42 | same seed, same documents |
| `--date` | 2026-12-09 | earliest signing date |
| `--out` | `target/doc-datagen` | output directory |
| `--knowledge-url` | none | import into knowledge |

Exit codes: 0 done, 1 knowledge refused or could not be reached, 2 bad options.
