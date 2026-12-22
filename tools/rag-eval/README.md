# rag-eval

Evaluation of the knowledge question answering (T207): builds the question set from doc-datagen's `manifest.json`,
asks knowledge's `/search` and `/answer`, and scores retrieval recall, citation accuracy, answer correctness and
refusals. Rules only by default; with `--judge` a model from another vendor also grades every answer, so Qwen's
answers are never graded by Qwen (docs/retro/p1.md 4.1, item 5). The judge goes through common-ai's `ModelClient`.

```bash
./mvnw -B -ntp -q install -DskipTests -pl tools/doc-datagen,tools/rag-eval -am
SERVER_PORT=8083 make dev-run S=knowledge                       # cloud session or remote host (see knowledge README)
make doc-datagen ARGS="--revise 1 --knowledge-url http://localhost:8083"
make rag-eval ARGS="--manifest target/doc-datagen/manifest.json"                  # rules only, no extra model calls
make rag-eval ARGS="--manifest target/doc-datagen/manifest.json --judge openai"   # needs TRUSTSCF_OPENAI_API_KEY
```

Wait until every version is indexed (`GET /api/knowledge/documents/{docId}/versions/{v}/index` says `INDEXED`)
before running, or recall will be low for the wrong reason.

| Option | Default | Meaning |
|---|---|---|
| `--manifest` | `target/doc-datagen/manifest.json` | doc-datagen output the questions are built from |
| `--knowledge-url` | `http://localhost:8083` | knowledge base URL |
| `--top-k` | 20 | search hits inspected for recall and route ranks (1..20) |
| `--concurrency` | 4 | questions in flight |
| `--out` | `target/rag-eval` | output directory |
| `--judge` | none | `openai` or `claude`; `qwen` is refused (it writes the answers) |
| `--judge-model` | `gpt-5.5` / `claude-haiku-5-5` | judge model |
| `--judge-effort` | `medium` | OpenAI `reasoning_effort` |
| `--set` | `all` | `base` (template questions), `hard` (hand-written) or `all`; with `hard` the template numbers are left at 0 |
| `--questions-only` | off | write `questions.json` and stop |

Outputs: `questions.json` (the set), `results.json` (per question: search ranks, best rerank score, answer, citations,
rule and judge verdicts), `summary.json` (headline numbers and the threshold sweep), `report.md`.

## Questions

| Category | From | Right outcome |
|---|---|---|
| FACT | every fact of the latest version of every document; the document is named by its parties or goods, not its title | answer contains the value, cites that document version |
| REVISION | a fact a revision changed (new value) and the value before it | uses the latest version |
| CROSS | the largest value of one fact across a kind of contract (only when the maximum is unique) | names the winner |
| UNANSWERABLE | `src/main/resources/unanswerable.txt`, written for the default data (seed 42) | refusal |

The hard set (T610, ADR-0034) is hand-written in `src/main/resources/hard-questions.json` for the default data
(seed 42, `--revise 1`); with other data the whole set is skipped and the run says so.

| Category | Asks | Right outcome |
|---|---|---|
| COLLOQUIAL | one fact in everyday words, without the clause's name | the value |
| MULTI_HOP | two to four statements combined, sometimes with arithmetic or a policy rule | the conclusion |
| COMPARE | two documents against each other | names the winner |
| NEAR_MISS | a plausible term a real document does not contain | refusal |

## Scores

- Retrieval: the gold hit is the first hit from an expected document version whose text contains the value. Recall@k,
  MRR@10. Each route is measured on its own (T209): the search is called with `debug: true`, the gold chunks are found
  in the expected versions' chunk lists (`GET .../versions/{v}/chunks`), and `vectorRoute@k`, `keywordRoute@k` and
  `fused@k` (k = 1, 5, 10, 30) count questions whose gold chunk is within the first k of that route's candidates.
  `topRerankScore` is the best chunk rerank score among the hits.
- Rules: values are normalised (spaces, digit-grouping commas, `2027年1月10日` → `2027-01-10`, `10天` → `10日`,
  full-width digits); every number with its unit must appear, not glued to other digits; sentence values use key phrases.
- Judge: `answer_correct` against the reference, `answer_supported` (all cited passages together support every claim)
  and per citation whether it gives evidence for the sentence citing it. A refusal is graded without a call. An
  unusable reply is retried once, then recorded as a judge failure; the run goes on.
- Hard set, reported under `hard` and never mixed into the numbers above: a question lists every statement its answer
  needs. `allEvidence@k` counts questions with all of them in the first k hits, `evidenceRecall@k` counts statements,
  and the route numbers use the same all-evidence rule. Questions whose evidence could not be looked up
  are left out of these and counted in `retrievalUnmeasured`. A matcher may list alternatives (`a|b`). Trust the judge over
  the rules here: an answer can contain the right numbers and the wrong conclusion.
- Threshold sweep: replays `min-rerank-score` from 0.00 to 0.80 on the recorded best rerank scores. Questions the run
  itself refused before the model are counted as unknown at lower thresholds, not guessed.

Results: `docs/eval/p2-rag-2026-12-10.md`, and the hard set in `docs/eval/rag-hard-2026-12-22.md`. Exit codes: 0 done, 1 knowledge unreachable, manifest
missing or judge key missing, 2 bad options.
