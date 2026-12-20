# TrustSCF web demo

Browser demo of the cold-chain story (P6). Vue 3 + Vite + TypeScript + Element Plus, see
[ADR-0031](../docs/adr/0031-web-demo-frontend.md). T601 is the skeleton: role-button login,
routing, the API client and one connectivity check. T602 adds the device page (设备与上链) and the
receivable page (应收与融资); the other story pages arrive in T603–T604.

## Pages

| Page | What it shows | Calls through gateway-edge |
|---|---|---|
| 设备与上链 `/iot` | Temperature per anchored window (average line, min–max band, 2–8 °C range), the window table, 「校验原文」 per window (recomputes the Merkle root from the original in S3 and compares it with the chain), the window's ledger history | `GET /api/iot/batches/{batch}/windows`, `GET .../windows/{window}/verification`, `GET /api/ledger/history/{key}` |
| 应收与融资 `/financing` | The P1 stage B story as steps: order, ship, receive, confirm, apply, approve, prepare the payout, operator confirmation, settle. Each step names the party that acts and offers a one-click role switch; 「仍以当前身份尝试」 shows the 403 the wrong party gets. Each command carries an `Idempotency-Key`, reused only when the outcome is unknown (network error, 5xx). The operator step has no button: the internal confirmation is never forwarded by the gateway, so the page shows the command an operator runs inside the network and a refresh button | `/api/scf/orders/**`, `/api/scf/receivables/**`, `/api/ledger/history/{key}` |

The story state (ids and the records scf-core returned, never a token) is kept in `sessionStorage`
under `trustscf.financing-flow`; 「重新开始」 clears it.

## Commands

| Command | What it does |
|---|---|
| `make web-build` | `npm ci`, ESLint, `vue-tsc`, Vitest, production bundle in `web/dist` |
| `make web-dev` | Dev server on http://localhost:5173, proxying `/api` and `/auth` to `TRUSTSCF_GATEWAY_URL` (default `http://localhost:8080`) |

Needs Node 26 (`.nvmrc`) and npm. No JDK.

## How it talks to the backend

- Same origin only: the dev server forwards `/api/**` and `/auth/**` to gateway-edge, so the
  gateway has no CORS configuration.
- Login: the three buttons call `POST /auth/demo/token` on gateway-edge, which exists only when
  the gateway runs with `GATEWAY_DEMO_LOGIN_ENABLED=true` (ADR-0010, "演示登录"). Turn that on in
  throwaway environments only: it hands out every demo role to anyone who can reach the gateway.
- The token is kept in `sessionStorage` (gone when the tab closes) and expires after 15 minutes.
- `src/api/client.ts` adds the bearer token, accepts only relative `/api/` paths, and turns errors
  into the platform shape (`title`, `code`, `requestId`); a 401 ends the session.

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
