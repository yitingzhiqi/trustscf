import type {
  CacheItem, CacheReport, LedgerMessageView, OperatorAction, OutboxMessageView, UsageItem, UsageReport,
} from '../api/admin'

/**
 * The admin page in the static demo (T621). Unlike the story pages this is not a recording: the numbers and the
 * failed messages below are made up, dated relative to today, and replaying or discarding changes this copy only.
 * The page says so. Rules (who may read, what can be replayed) follow the real services.
 */

const PATHS = /^\/api\/(?:llm-gateway|ledger|scf)\/ops\//
const DAY = 86_400_000
const DAYS = 14
const PRICES: Record<string, [input: number, output: number]> = {
  'qwen/qwen-plus': [0.8, 2],
  'qwen/text-embedding-v4': [0.5, 0],
  'qwen/qwen3-rerank': [0.5, 0],
  'deepseek/deepseek-flash': [2, 8],
}

/** One day of one caller's requests to one model; everything the two reports show is added up from these. */
interface Sample {
  offset: number
  callerId: string
  endpoint: string
  requested: string
  /** Null: no provider answered. */
  served: string | null
  hits: number
  misses: number
  skipped: number
  bypassed: number
  /** Tokens per request. */
  prompt: number
  completion: number
}

function samples(): Sample[] {
  const rows: Sample[] = []
  for (let offset = 0; offset < DAYS; offset++) {
    // Fewer requests on two days of seven, and a little different every day.
    const load = (offset % 7 < 2 ? 0.4 : 1) * (1 + (offset * 5 % 4) / 10)
    const n = (base: number) => Math.round(base * load)
    const base = { offset, bypassed: 0, skipped: 0 }
    rows.push(
      { ...base, callerId: 'knowledge', endpoint: 'chat', requested: 'qwen/qwen-plus', served: 'qwen/qwen-plus',
        hits: n(14), misses: n(38), prompt: 2350, completion: 310 },
      { ...base, callerId: 'knowledge', endpoint: 'embeddings', requested: 'qwen/text-embedding-v4',
        served: 'qwen/text-embedding-v4', hits: n(22), misses: n(41), prompt: 480, completion: 0 },
      { ...base, callerId: 'knowledge', endpoint: 'rerank', requested: 'qwen/qwen3-rerank',
        served: 'qwen/qwen3-rerank', hits: n(9), misses: n(43), prompt: 3900, completion: 0 },
      { ...base, callerId: 'risk-agent', endpoint: 'chat', requested: 'qwen/qwen-plus', served: 'qwen/qwen-plus',
        hits: n(3), misses: n(46), skipped: n(8), bypassed: n(2), prompt: 4100, completion: 260 },
    )
    // One bad afternoon: Qwen failed over to DeepSeek, and a few requests got no answer at all.
    if (offset === 3) {
      rows.push(
        { ...base, callerId: 'risk-agent', endpoint: 'chat', requested: 'qwen/qwen-plus',
          served: 'deepseek/deepseek-flash', hits: 0, misses: 17, prompt: 4100, completion: 240 },
        { ...base, callerId: 'risk-agent', endpoint: 'chat', requested: 'qwen/qwen-plus', served: null,
          hits: 0, misses: 4, prompt: 0, completion: 0 },
      )
    }
  }
  return rows
}

const split = (model: string): [string, string] => {
  const slash = model.indexOf('/')
  return [model.slice(0, slash), model.slice(slash + 1)]
}

function money(served: string, requests: number, sample: Sample): number {
  const [input, output] = PRICES[served]!
  return requests * (sample.prompt * input + sample.completion * output) / 1_000_000
}

function usageReport(from: string, to: string, today: number): UsageReport {
  const items: UsageItem[] = []
  let requests = 0
  let cost = 0
  let saved = 0
  for (const s of samples()) {
    const date = new Date(today - s.offset * DAY).toISOString().slice(0, 10)
    if (date < from || date > to) continue
    const paid = s.misses + s.skipped + s.bypassed
    const all = paid + s.hits
    const [provider, model] = s.served ? split(s.served) : [null, null]
    const rowCost = s.served ? money(s.served, paid, s) : 0
    const rowSaved = s.served ? money(s.served, s.hits, s) : 0
    if (s.served) {
      requests += all
      cost += rowCost
      saved += rowSaved
    }
    items.push({
      date, callerId: s.callerId, provider, model, currency: s.served ? 'CNY' : null, requests: all,
      cacheHits: s.hits, failures: s.served ? 0 : all, promptTokens: all * s.prompt,
      completionTokens: all * s.completion, totalTokens: all * (s.prompt + s.completion),
      cost: rowCost.toFixed(8), savedCost: s.hits > 0 ? rowSaved.toFixed(8) : null, priceMissingRequests: 0,
      usageMissingRequests: 0,
    })
  }
  items.sort((a, b) => a.date.localeCompare(b.date) || a.callerId.localeCompare(b.callerId))
  const totals = requests === 0 ? []
    : [{ currency: 'CNY', requests, cost: cost.toFixed(8), savedCost: saved.toFixed(8) }]
  return { from, to, callerId: null, items, totals }
}

function cacheReport(from: string, to: string, today: number): CacheReport {
  const items = new Map<string, CacheItem>()
  for (const s of samples()) {
    const date = new Date(today - s.offset * DAY).toISOString().slice(0, 10)
    if (date < from || date > to) continue
    const [provider, model] = split(s.requested)
    const key = [s.callerId, s.endpoint, s.requested].join(' ')
    const item = items.get(key) ?? {
      callerId: s.callerId, endpoint: s.endpoint, provider, model, requests: 0, hits: 0, semanticHits: 0, misses: 0,
      skipped: 0, bypassed: 0, unavailable: 0, disabled: 0, savedTokens: 0,
    }
    item.requests += s.hits + s.misses + s.skipped + s.bypassed
    item.hits += s.hits
    item.misses += s.misses
    item.skipped += s.skipped
    item.bypassed += s.bypassed
    item.savedTokens += s.hits * (s.prompt + s.completion)
    items.set(key, item)
  }
  return { from, to, items: [...items.values()] }
}

interface Stored {
  message: LedgerMessageView | OutboxMessageView
  lastError: string | null
  actions: OperatorAction[]
}

function sampleMessages(now: number): Record<'ledger' | 'scf', Stored[]> {
  const ago = (hours: number) => new Date(now - hours * 3_600_000).toISOString()
  const hash = '5e1f0c7a94d23b8867aa10c2f4d9be3371c05a6e8f2b94d01c7e6a35b8f0d214'
  return {
    ledger: [
      {
        message: { messageId: 41, kind: 'STATE_CHANGE', businessKey: 'RCV-90000000000000017', hash: null,
          from: 'CONFIRMED', to: 'FINANCING_REQUESTED', status: 'FAILED', attempts: 1,
          lastErrorCode: 'LEDGER.STATE_MISMATCH', createdAt: ago(20) },
        lastError: 'On-chain state is CREATED, expected CONFIRMED', actions: [],
      },
      {
        message: { messageId: 57, kind: 'ANCHOR', businessKey: 'recon:SAMPLE-0007:INVOICE:INV-0031', hash,
          from: null, to: null, status: 'FAILED', attempts: 1, lastErrorCode: 'LEDGER.HASH_CONFLICT',
          createdAt: ago(9) },
        lastError: 'Another hash is already anchored for this business key', actions: [],
      },
      {
        message: { messageId: 63, kind: 'ANCHOR', businessKey: 'IOT:dev:SAMPLE-0007:20260101T0800Z',
          hash: hash.split('').reverse().join(''), from: null, to: null, status: 'DEAD', attempts: 10,
          lastErrorCode: 'LEDGER.CHAIN_UNAVAILABLE', createdAt: ago(5) },
        lastError: 'The chain node did not answer', actions: [],
      },
    ],
    scf: [
      {
        message: { id: '90000000000000342', type: 'STATE_CHANGE', businessKey: 'RCV-90000000000000021', hash: null,
          from: 'FINANCED', to: 'SETTLED', status: 'FAILED', attempts: 1, lastErrorCode: 'LEDGER.STATE_MISMATCH',
          createdAt: ago(3) },
        lastError: 'LEDGER.STATE_MISMATCH', actions: [],
      },
    ],
  }
}

const answer = (body: unknown): Response =>
  new Response(JSON.stringify(body), { status: 200, headers: { 'Content-Type': 'application/json' } })

function refuse(status: number, title: string, code: string, detail: string): Response {
  return new Response(JSON.stringify({ status, title, code, detail }), {
    status, headers: { 'Content-Type': 'application/problem+json' },
  })
}

export const OPERATOR_LOGIN = { callerId: 'OPERATOR-0001', roles: ['OPERATOR'] }

export interface StaticAdmin {
  /** Whether a path (without query) belongs to the operators' endpoints. */
  handles(path: string): boolean
  respond(method: string, url: URL, persona: string, body: string | null): Response
}

export function createStaticAdmin(now: () => number = Date.now): StaticAdmin {
  const messages = sampleMessages(now())

  function act(service: 'ledger' | 'scf', stored: Stored, action: string, body: string | null): Response {
    const { message } = stored
    const code = service === 'ledger' ? 'LEDGER.MESSAGE' : 'SCF.OUTBOX_MESSAGE'
    const open = message.status === 'FAILED' || message.status === 'DEAD'
    const record = (name: OperatorAction['action'], reason: string | null) => stored.actions.push({
      action: name, operatorId: OPERATOR_LOGIN.callerId, reason, fromStatus: message.status,
      fromErrorCode: message.lastErrorCode, createdAt: new Date(now()).toISOString(),
    })
    if (action === 'discard') {
      const { reason } = JSON.parse(body ?? '{}') as { reason?: string }
      if (!reason?.trim()) return refuse(400, 'Bad Request', 'COMMON.VALIDATION_FAILED', 'Request validation failed')
      if (message.status !== 'DISCARDED') {
        if (!open) return refuse(409, 'Conflict', `${code}_NOT_DISCARDABLE`, `The message is ${message.status}`)
        record('DISCARD', reason)
        message.status = 'DISCARDED'
      }
      return answer(stored)
    }
    if (!open || message.lastErrorCode === 'LEDGER.HASH_CONFLICT') {
      return refuse(409, 'Conflict', `${code}_NOT_REPLAYABLE`, open
        ? 'The message was rejected with LEDGER.HASH_CONFLICT, which a replay cannot change'
        : `The message is ${message.status}`)
    }
    record('REPLAY', null)
    // ledger tries at once; scf-core only puts the message back in its queue.
    message.status = service === 'ledger' ? 'SUCCEEDED' : 'PENDING'
    message.lastErrorCode = null
    stored.lastError = null
    return answer(stored)
  }

  return {
    handles: (path) => PATHS.test(path),

    respond(method, url, persona, body) {
      if (persona !== 'OPERATOR') return refuse(403, 'Forbidden', 'COMMON.FORBIDDEN', 'Access denied')
      const [, , service, , , id, action] = url.pathname.split('/')
      if (service === 'llm-gateway') {
        const from = url.searchParams.get('from') ?? ''
        const to = url.searchParams.get('to') ?? ''
        return answer(url.pathname.endsWith('/usage') ? usageReport(from, to, now()) : cacheReport(from, to, now()))
      }
      const stored = messages[service as 'ledger' | 'scf']
      const idOf = (s: Stored) => String('messageId' in s.message ? s.message.messageId : s.message.id)
      if (!id) {
        const after = Number(url.searchParams.get('afterId') ?? 0)
        return answer(stored.map((s) => s.message)
          .filter((m) => m.status === 'FAILED' || m.status === 'DEAD')
          .filter((m) => Number('messageId' in m ? m.messageId : m.id) > after))
      }
      const found = stored.find((s) => idOf(s) === id)
      if (!found) return refuse(404, 'Not Found', 'COMMON.NOT_FOUND', 'No such message')
      return method === 'POST' && action ? act(service as 'ledger' | 'scf', found, action, body) : answer(found)
    },
  }
}
