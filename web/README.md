# TrustSCF web demo

Browser demo of the cold-chain story (P6). Vue 3 + Vite + TypeScript + Element Plus, see
[ADR-0031](../docs/adr/0031-web-demo-frontend.md). T601 is the skeleton: role-button login,
routing and the API client. T602 adds the device page (设备与上链) and the receivable page
(应收与融资); T603 the reconciliation page (四方对账) and the document Q&A page (文档问答); T604 the
risk agent page (风控 Agent) and the overview timeline (总览). T605 adds the one-command demo environment and the
Playwright smoke test.

## Pages

| Page | What it shows | Calls through gateway-edge |
|---|---|---|
| 总览 `/` | One shipment as a seven-stage timeline: shipped, readings anchored (windows, anchored, excursion readings), received, receivable confirmed, financing (with the tab's risk advice and the funder's decision), settled, reconciled (discrepancy count). Ids come from this tab's financing flow or are typed in; read-only. A stage the current persona may not read says so (403) | `GET /api/scf/orders/{id}`, `.../receivables/{id}`, `.../financings/{id}`, `GET /api/iot/batches/{b}/windows`, `GET /api/reconcile/batches/{b}/runs/latest`, `GET /api/risk-agent/proposals/{id}` (funders only) |
| 设备与上链 `/iot` | Temperature per anchored window (average line, min–max band, 2–8 °C range), the window table, 「校验原文」 per window (recomputes the Merkle root from the original in S3 and compares it with the chain), the window's ledger history | `GET /api/iot/batches/{batch}/windows`, `GET .../windows/{window}/verification`, `GET /api/ledger/history/{key}` |
| 应收与融资 `/financing` | The P1 stage B story as steps: order, ship, receive, confirm, apply, approve, prepare the payout, operator confirmation, settle. Each step names the party that acts and offers a one-click role switch; 「仍以当前身份尝试」 shows the 403 the wrong party gets. Each command carries an `Idempotency-Key`, reused only when the outcome is unknown (network error, 5xx). The operator step has no button: the internal confirmation is never forwarded by the gateway, so the page shows the command an operator runs inside the network and a refresh button | `/api/scf/orders/**`, `/api/scf/receivables/**`, `/api/ledger/history/{key}` |
| 四方对账 `/reconcile` | The batch's documents as an order × (order, receipt, invoice, payment) grid, linked the way the reconciler links them (receipts and invoices by order number, payments by invoice number, the rest in a 未关联 row). Cells holding a document of a finding are red, cells a `MISSING_*` finding expects are outlined, the selected finding's documents are framed and their ledger history shown. Each finding can be arbitrated against the chain (TAMPERED / AUTHENTIC / UNDECIDABLE, MATCH or MISMATCH per document). 「重新对账」 is safe to repeat: the same input returns the stored run | `GET /api/reconcile/batches/{b}/documents`, `GET .../runs/latest`, `POST .../runs`, `GET /api/reconcile/discrepancies/{id}/arbitration` |
| 风控 Agent `/risk-agent` | Funders only. 「请 Agent 评估」 a `REQUESTED` financing (prefilled from the flow): the advice card (recommendation, risk level, reasons, evidence with verified or not, downgrade, expiry and status), and the run's tool calls replayed turn by turn; a step whose result the injection guard flagged is red with its signals. 「确认批准」/「确认拒绝」 open a confirmation dialog, and only its confirm button sends the decision; overriding the advice or deciding a `MANUAL_REVIEW` needs a reason first. A free question runs the agent the same way. 「核验运行记录」 recomputes the run summary and compares it with the chain | `POST /api/risk-agent/financing-reviews`, `GET .../proposals/{id}`, `POST .../proposals/{id}/decision`, `POST .../runs`, `GET .../runs/{id}`, `GET .../runs/{id}/verification` |
| 文档问答 `/knowledge` | Ask about contracts and policies; the answer appears while it is written, then the checked version with citations replaces it; `[n]` in the answer opens the original with the passage marked at its offsets, and 「核验原文」 re-hashes it against the chain. Citations are laid out side by side per document, refusals say why, warnings (a tampered original, ...) and degraded search steps are listed. The search debug panel (vector and BM25 ranks, RRF, rerank scores) runs one extra search only when opened | `POST /api/knowledge/answer/stream`, `POST /api/knowledge/search` (`debug: true`), `GET /api/knowledge/documents/{id}/versions/{v}/content`, `.../verification` |
| 后台管理 `/admin` | Operators only (T621). Usage and cost per day, caller and served model; cache results per caller, endpoint and requested model with the hit rate; failed messages of ledger and scf-core with what to do about each. Replay is one click (the server keeps the idempotency key); discard asks for a reason first and is final. The static demo shows made-up sample data here (`src/static/admin.ts`) and says so | `GET /api/llm-gateway/ops/usage`, `.../ops/cache`, `/api/ledger/ops/messages/**`, `/api/scf/ops/outbox/**` |

The story state (ids and the records scf-core returned, never a token) is kept in `sessionStorage`
under `trustscf.financing-flow`; 「重新开始」 clears it. The risk page keeps its last proposal or run id, and the
key of a request whose outcome is unknown, under `trustscf.risk-agent`.

## Commands

| Command | What it does |
|---|---|
| `make web-build` | `npm ci`, ESLint, `vue-tsc`, Vitest, production bundle in `web/dist` |
| `make web-dev` | Dev server on http://localhost:5173, proxying `/api` and `/auth` to `TRUSTSCF_GATEWAY_URL` (default `http://localhost:8080`) |

Needs Node 26 (`.nvmrc`) and npm. No JDK.

## How it talks to the backend

- Same origin only: the dev server forwards `/api/**` and `/auth/**` to gateway-edge, so the
  gateway has no CORS configuration.
- Login: the four buttons call `POST /auth/demo/token` on gateway-edge, which exists only when
  the gateway runs with `GATEWAY_DEMO_LOGIN_ENABLED=true` (ADR-0010, "演示登录"). Turn that on in
  throwaway environments only: it hands out every demo role to anyone who can reach the gateway.
- The token is kept in `sessionStorage` (gone when the tab closes) and expires after 15 minutes.
- `src/api/client.ts` adds the bearer token, accepts only relative `/api/` paths, and turns errors
  into the platform shape (`title`, `code`, `requestId`); a 401 ends the session.

## Demo environment and smoke test (T605)

`make demo-web` starts every backend the pages need, gateway-edge with the demo login on `:38086`, and the built
pages served by `vite preview` on http://127.0.0.1:4173 (same `/api`, `/auth` proxy as the dev server, see
`vite.config.ts`). `make demo-web-smoke` runs the Playwright story in `e2e/` against it, `make demo-web-down`
removes it. Details, data and prerequisites: [docs/demo/web.md](../docs/demo/web.md).

| Command | What it does |
|---|---|
| `npm run e2e` | Playwright (`e2e/playwright.config.ts`); needs `TRUSTSCF_E2E_OPERATOR_TOKEN`, which `make demo-web-smoke` passes |

The smoke test is not part of `make web-build`: it needs the whole backend and the real model.

## Trying it end to end (cloud session)

Run each command in its own terminal from the repository root. `make dev-run` needs Docker for the
throwaway MySQL and Redis containers (see `docs/cloud-debugging.md`).

```bash
# 1. ledger on :8081 (in-memory chain, throwaway MySQL)
SERVER_PORT=8081 make dev-run S=ledger

# 2. gateway-edge on :8080 with demo login, routing /api/ledger to the ledger above
export GATEWAY_JWT_SECRET=$(openssl rand -base64 32)
GATEWAY_DEMO_LOGIN_ENABLED=true LEDGER_URI=http://localhost:8081 make dev-run S=gateway-edge

# 3. the web demo on :5173
make web-dev
```

Open http://localhost:5173, click 「买方 BUYER-0001」, then 「查询链上历史」 on the overview page. The
card shows ledger's answer (`GET /api/ledger/history/{businessKey}`; `[]` for a key nothing was
anchored under), not a 401. 「退出」 returns to the login page.

## Static demo (T607)

`make web-static` builds `web/dist-static`: the same pages, but every `/api` and `/auth` call is answered from a
recording of the real backend (`src/static/fixtures.json`, replayed by `src/static/replay.ts`), routes use the hash
and paths are relative, so any static host can serve it. A banner on every page says it is a static demo; the
agent and the Q&A do not call the model, and only the recorded story and example questions work. The operator's
payout confirmation gets a 「模拟运维确认（静态演示）」 button. GitHub Pages deployment:
`.github/workflows/static-demo-pages.yml`. Recording again: [docs/demo/web.md](../docs/demo/web.md#静态演示版t607).
`npm run build:static` also builds the API reference (T613, ADR-0037) into `dist-static/api-docs`: `api-docs/` holds the
page, `scripts/build-api-docs.mjs` adds Swagger UI from `node_modules` and the documents from `docs/api`.
`e2e/static.spec.ts` walks the story against `dist-static` with no backend (`TRUSTSCF_E2E_STATIC=1`).
