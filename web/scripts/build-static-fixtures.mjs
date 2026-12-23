#!/usr/bin/env node
// Turns a recording of the story (web/e2e/record.ts, TRUSTSCF_E2E_HAR) into the answers the static demo replays
// (src/static/fixtures.json, T607). Drops every token: what stays is which persona sent what.
/* eslint-disable no-console -- a command-line tool, run by hand; it prints counts, never a token */
//
//   node scripts/build-static-fixtures.mjs <recording.jsonl> [src/static/fixtures.json]
import { readFileSync, writeFileSync } from 'node:fs'

const [input, output = new URL('../src/static/fixtures.json', import.meta.url).pathname] = process.argv.slice(2)
if (!input) {
  console.error('usage: build-static-fixtures.mjs <recording.jsonl> [fixtures.json]')
  process.exit(2)
}

const lines = readFileSync(input, 'utf8').split('\n').filter(Boolean).map((line) => JSON.parse(line))
lines.sort((a, b) => a.seq - b.seq)

const tokens = new Map()
const personas = {}
for (const line of lines) {
  if (line.path !== '/auth/demo/token' || line.status !== 200) continue
  const { persona } = JSON.parse(line.requestBody)
  const { accessToken, callerId, roles } = JSON.parse(line.body)
  tokens.set(accessToken, persona)
  personas[persona] = { callerId, roles }
}

// Same rule as src/static/replay.ts: only these commands move the story on.
const ADVANCING = [/^\/api\/scf\//, /^\/api\/risk-agent\/financing-reviews$/, /^\/api\/risk-agent\/proposals\/[^/]+\/decision$/]
const advancing = (e) => Boolean(e.marker)
  || (e.method !== 'GET' && ADVANCING.some((p) => p.test(e.path.split('?')[0])))

/**
 * The page asks for answers as an event stream (T622). What is kept is the finished answer, as the endpoint without
 * streaming returns it; src/static/replay.ts cuts it into pieces again. Null when the stream broke off.
 */
function finishedAnswer(line) {
  if (line.path !== '/api/knowledge/answer/stream') return line
  const path = '/api/knowledge/answer'
  if (!(line.contentType ?? '').startsWith('text/event-stream')) return { ...line, path }
  const result = /^event: ?result\r?\ndata: ?(.*)$/m.exec(line.body)
  return result ? { ...line, path, contentType: 'application/json', body: result[1] } : null
}

const JWT = /eyJ[\w-]+\.[\w-]+\.[\w-]+/g
const exchanges = []
const seen = new Set()
let segment = 0
for (const recorded of lines) {
  const line = finishedAnswer(recorded)
  if (!line || line.path?.startsWith('/auth/')) continue
  if (line.marker) {
    exchanges.push({ seq: line.seq, persona: null, method: 'MARK', path: '', requestBody: null, status: 200,
      contentType: null, body: '', at: line.at, marker: line.marker })
    segment++
    continue
  }
  const token = (line.authorization ?? '').replace(/^Bearer\s+/i, '')
  const exchange = {
    seq: line.seq,
    persona: tokens.get(token) ?? null,
    method: line.method,
    path: line.path,
    requestBody: line.requestBody ?? null,
    status: line.status,
    contentType: line.contentType,
    body: line.body.replace(JWT, '<token>'),
    at: line.at,
  }
  if (advancing(exchange)) segment++
  // The same answer to the same request within one stage of the story: keep the first.
  const key = JSON.stringify([segment, exchange.persona, exchange.method, exchange.path, exchange.requestBody,
    exchange.status, exchange.body])
  if (!advancing(exchange) && seen.has(key)) continue
  seen.add(key)
  exchanges.push(exchange)
}

for (const p of ['BUYER', 'SUPPLIER', 'FUNDER']) {
  if (!personas[p]) throw new Error(`the recording has no login as ${p}`)
}
const fixtures = { recordedAt: new Date(lines[0].at).toISOString(), personas, exchanges }
writeFileSync(output, JSON.stringify(fixtures, null, 1) + '\n')
console.log(`${exchanges.length} exchanges (${lines.length} recorded) -> ${output}`)
