/**
 * Static demo (T607): a `fetch` that answers from what the real backend returned when the story was recorded
 * (web/e2e/record.ts, then web/scripts/build-static-fixtures.mjs), so the pages run with no gateway, no services
 * and no model call.
 *
 * The recording is one timeline. Commands that change the story's state (scf-core commands, the risk review and
 * the funder's decision, the operator's confirmation) move a cursor along it; a read answers with the last
 * recorded answer before the next such command, so every page shows the story as far as the visitor has taken
 * it. Who asks matters: the buyer trying to ship gets the 403 that was recorded for the buyer.
 *
 * The operator is not in the recording: the admin page (T621) works on made-up sample data, see admin.ts.
 */

import { createStaticAdmin, OPERATOR_LOGIN } from './admin'

export type Persona = 'BUYER' | 'SUPPLIER' | 'FUNDER'

export interface RecordedExchange {
  seq: number
  /** Persona whose token sent the request; null when none was sent. */
  persona: Persona | null
  method: string
  /** Path and query, as the page sent it. */
  path: string
  /** Request body (JSON as sent), or null. */
  requestBody: string | null
  status: number
  contentType: string | null
  body: string
  /** Epoch milliseconds when it was recorded (expiry times are moved forward by the time since then). */
  at: number
  /** Set on a timeline marker that is not a request, e.g. 'operator-confirmation'. */
  marker?: string
}

export interface Fixtures {
  recordedAt: string
  personas: Record<Persona, { callerId: string, roles: string[] }>
  exchanges: RecordedExchange[]
}

/** What the static pages answer with for anything the recording does not hold. */
export const NOT_RECORDED_CODE = 'STATIC_DEMO_NOT_RECORDED'

const STATIC_TOKEN_PREFIX = 'static-demo-'
const OPERATOR = 'OPERATOR'
/** Services that check the caller's role on every record. */
const STORY_ONLY = [/^\/api\/scf\//, /^\/api\/risk-agent\//]
/** Long enough for a visit; the static token opens nothing anyway. */
const SESSION_SECONDS = 8 * 3600

const ADVANCING = [
  /^\/api\/scf\//,
  /^\/api\/risk-agent\/financing-reviews$/,
  /^\/api\/risk-agent\/proposals\/[^/]+\/decision$/,
]

/** Commands that move the story on; other POSTs (questions, searches, re-reconciling) only read. */
export function isAdvancing(exchange: Pick<RecordedExchange, 'method' | 'path' | 'marker'>): boolean {
  if (exchange.marker) return true
  return exchange.method !== 'GET' && ADVANCING.some((pattern) => pattern.test(exchange.path.split('?')[0]!))
}

/** Reads of the story's own records (orders, receivables, financings, advice): their answers change as it goes. */
const STORY_READS = [/^\/api\/scf\//, /^\/api\/risk-agent\/proposals\//]

/** The first object in a JSON value whose `id` is the given one (string or number). */
function findById(value: unknown, id: string): Record<string, unknown> | null {
  if (Array.isArray(value)) {
    for (const item of value) {
      const found = findById(item, id)
      if (found) return found
    }
    return null
  }
  if (value === null || typeof value !== 'object') return null
  const record = value as Record<string, unknown>
  if (String(record.id) === id) return record
  for (const child of Object.values(record)) {
    const found = findById(child, id)
    if (found) return found
  }
  return null
}

function ok(status: number): boolean {
  return status >= 200 && status < 300
}

/** The body as compared between a request and the recording: parsed and re-serialised, so spacing never matters. */
function canonical(body: string | null | undefined): string | null {
  if (body === null || body === undefined || body === '') return null
  try {
    return JSON.stringify(JSON.parse(body))
  } catch {
    return body
  }
}

/** Moves every `expiresAt` forward by `shift` ms, so an advice or a payout confirmation is still valid when replayed. */
export function shiftExpiry(body: string, shift: number): string {
  return body.replace(/("expiresAt"\s*:\s*")([^"]+)(")/g, (all, open: string, value: string, close: string) => {
    const time = Date.parse(value)
    return Number.isNaN(time) ? all : `${open}${new Date(time + shift).toISOString()}${close}`
  })
}

function problem(status: number, title: string, detail?: string): Response {
  return new Response(JSON.stringify({ status, title, code: NOT_RECORDED_CODE, detail }), {
    status,
    headers: { 'Content-Type': 'application/problem+json' },
  })
}

export interface StaticBackend {
  fetch: typeof fetch
  /** Plays the operator's confirmation of the payout (the real one runs inside the network, never in the browser). */
  confirmOperator(): boolean
  /** True once the story has reached the operator's step and the confirmation has not been played yet. */
  operatorPending(): boolean
}

/** Where the cursor survives a reload of the tab, next to the story state the financing page keeps. */
export const CURSOR_KEY = 'trustscf.static-demo-cursor'

/** The page asks for the answer as a stream (T622); the recording holds the finished answer under ANSWER_PATH. */
const ANSWER_PATH = '/api/knowledge/answer'
const ANSWER_STREAM_PATH = `${ANSWER_PATH}/stream`
const PIECE_LENGTH = 3

/** Plays a recorded answer back in small pieces, in knowledge's event format. The pace is made up, the text is not. */
async function streamed(recorded: Response, pieceDelay: number, signal: AbortSignal | null | undefined): Promise<Response> {
  if (!recorded.ok) return recorded
  const answer = JSON.parse(await recorded.text()) as { answered: boolean, answer: string }
  const events: string[] = []
  const text = answer.answered ? [...answer.answer] : []
  for (let i = 0; i < text.length; i += PIECE_LENGTH) {
    events.push(`event: delta\ndata: ${JSON.stringify({ text: text.slice(i, i + PIECE_LENGTH).join('') })}\n\n`)
  }
  events.push(`event: result\ndata: ${JSON.stringify(answer)}\n\n`)
  const encoder = new TextEncoder()
  let next = 0
  const body = new ReadableStream<Uint8Array>({
    async pull(controller) {
      await new Promise((resolve) => setTimeout(resolve, pieceDelay))
      if (signal?.aborted) {
        controller.error(new DOMException('The question was dropped', 'AbortError'))
        return
      }
      controller.enqueue(encoder.encode(events[next++]!))
      if (next === events.length) controller.close()
    },
  })
  return new Response(body, { status: 200, headers: { 'Content-Type': 'text/event-stream' } })
}

export function createStaticBackend(
  fixtures: Fixtures,
  now: () => number = Date.now,
  storage: Pick<Storage, 'getItem' | 'setItem'> | null = null,
  pieceDelay = 40,
): StaticBackend {
  const timeline = [...fixtures.exchanges].sort((a, b) => a.seq - b.seq)
  const saved = Number(storage?.getItem(CURSOR_KEY) ?? Number.NaN)
  const admin = createStaticAdmin(now)
  let cursor = Number.isInteger(saved) ? saved : -1

  function moveTo(seq: number): void {
    cursor = seq
    storage?.setItem(CURSOR_KEY, String(seq))
  }

  /** Seq of the next successful command after the cursor: reads answer with what was recorded before it. */
  function limit(): number {
    const next = timeline.find((e) => e.seq > cursor && isAdvancing(e) && ok(e.status))
    return next ? next.seq : Number.POSITIVE_INFINITY
  }

  function respond(exchange: RecordedExchange, replacement?: string): Response {
    const status = replacement === undefined ? exchange.status : 200
    if (status === 204 || status === 304) return new Response(null, { status })
    const body = shiftExpiry(replacement ?? exchange.body, now() - exchange.at)
    const headers: Record<string, string> = {}
    if (exchange.contentType) headers['Content-Type'] = exchange.contentType
    return new Response(body, { status, headers })
  }

  function login(body: string | null): Response {
    let persona: string | undefined
    try {
      persona = (JSON.parse(body ?? '{}') as { persona?: string }).persona
    } catch {
      persona = undefined
    }
    const known = persona === OPERATOR ? OPERATOR_LOGIN : fixtures.personas[persona as Persona]
    if (!known) return problem(400, '静态演示只有买方、供应商、资金方和运维四个角色')
    return new Response(JSON.stringify({
      accessToken: STATIC_TOKEN_PREFIX + persona,
      tokenType: 'Bearer',
      expiresIn: SESSION_SECONDS,
      callerId: known.callerId,
      roles: known.roles,
    }), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }

  function personaOf(headers: Headers): Persona | typeof OPERATOR | null {
    const value = headers.get('Authorization') ?? ''
    const token = value.replace(/^Bearer\s+/i, '')
    if (!token.startsWith(STATIC_TOKEN_PREFIX)) return null
    const persona = token.slice(STATIC_TOKEN_PREFIX.length) as Persona | typeof OPERATOR
    return persona === OPERATOR || persona in fixtures.personas ? persona : null
  }

  function read(method: string, path: string, persona: Persona | null, body: string | null): Response {
    const same = timeline.filter((e) => !e.marker && e.method === method && e.path === path)
    if (same.length === 0) {
      return problem(404, '静态演示没有录制这个请求', `${method} ${path.split('?')[0]}：可以按页面上的示例操作，或运行 make demo-web 连真实后端`)
    }
    // A question or search: only the recorded wording has an answer.
    let candidates = same
    if (method !== 'GET') {
      const wanted = canonical(body)
      candidates = same.filter((e) => canonical(e.requestBody) === wanted)
      if (candidates.length === 0) {
        return problem(404, '静态演示只录制了示例问题的回答', '请点页面上的示例问题；自由提问需要运行 make demo-web 连真实后端和千问')
      }
    }
    // A persona that was refused keeps its refusal; otherwise any persona's answer shows the latest state.
    const mine = candidates.filter((e) => e.persona === persona)
    const refused = mine.some((e) => !ok(e.status))
    const succeeded = candidates.filter((e) => ok(e.status))
    const pool = refused ? mine : succeeded.length > 0 ? succeeded : candidates
    const before = pool.filter((e) => e.seq < limit())
    const recorded = before.length > 0 ? before[before.length - 1]! : null
    // A command replayed since may hold a newer state of the same record than any recorded read.
    const derived = method === 'GET' && !refused ? fromCommands(path) : null
    if (derived && (!recorded || derived.seq > recorded.seq)) return respond(derived.exchange, derived.body)
    if (recorded) return respond(recorded)
    // Nothing recorded yet at this point of the story. For the story's own records, a later answer would show a
    // future state (an approval before the decision), so say so; other reads do not change with the story.
    if (STORY_READS.some((pattern) => pattern.test(path))) {
      return problem(404, '静态演示没有录到这一步时的这条记录', '请按页面上的步骤顺序操作')
    }
    return respond(pool[0]!)
  }

  /**
   * The latest successful command replayed so far whose answer holds the record a GET asks for (same service, an
   * object whose id is the path's last segment), e.g. the financing as the apply command returned it.
   */
  function fromCommands(path: string): { seq: number, exchange: RecordedExchange, body: string } | null {
    const bare = path.split('?')[0]!
    if (!STORY_READS.some((pattern) => pattern.test(bare))) return null
    const service = bare.split('/').slice(0, 3).join('/') + '/'
    const id = decodeURIComponent(bare.slice(bare.lastIndexOf('/') + 1))
    for (let i = timeline.length - 1; i >= 0; i--) {
      const e = timeline[i]!
      if (e.seq > cursor || e.marker || !isAdvancing(e) || !ok(e.status) || !e.path.startsWith(service)) continue
      let parsed: unknown
      try {
        parsed = JSON.parse(e.body)
      } catch {
        continue
      }
      const found = findById(parsed, id)
      if (found) return { seq: e.seq, exchange: e, body: JSON.stringify(found) }
    }
    return null
  }

  function command(method: string, path: string, persona: Persona | null, body: string | null): Response {
    const same = timeline.filter((e) => !e.marker && e.method === method && e.path === path && e.persona === persona)
    if (same.length === 0) {
      const anyone = timeline.some((e) => e.method === method && e.path === path)
      return anyone
        ? problem(409, '静态演示没有录制以当前身份执行这一步', '请按页面提示切换到负责这一步的角色')
        : problem(404, '静态演示只能按录制的故事顺序操作', '请点「重新开始」从下单走起')
    }
    // Only the recorded request: replaying it for another body (a rejection, an edited amount) would show the
    // recorded outcome as if it were the visitor's.
    const wanted = canonical(body)
    const matching = same.filter((e) => canonical(e.requestBody) === wanted)
    if (matching.length === 0) {
      return problem(409, '静态演示只录制了这一步的默认操作', `录到的请求：${same[0]!.requestBody ?? '（无请求体）'}；其他选择需要运行 make demo-web 连真实后端`)
    }
    // The next time this command ran, or, past the end of the recording (the story was started again), the first.
    const chosen = matching.find((e) => e.seq > cursor) ?? matching[0]!
    if (ok(chosen.status)) moveTo(chosen.seq)
    return respond(chosen)
  }

  function nextOperatorMarker(): RecordedExchange | undefined {
    return timeline.find((e) => e.marker === 'operator-confirmation' && e.seq > cursor && e.seq === limit())
  }

  const staticFetch: typeof fetch = async (input, init) => {
    const url = new URL(typeof input === 'string' ? input : input instanceof URL ? input.href : input.url, 'http://static.invalid')
    const path = url.pathname + url.search
    const method = (init?.method ?? 'GET').toUpperCase()
    const body = typeof init?.body === 'string' ? init.body : null
    if (path === '/auth/demo/token' && method === 'POST') return login(body)
    const persona = personaOf(new Headers(init?.headers))
    if (persona === null) return problem(401, '请先登录')
    if (admin.handles(url.pathname)) return admin.respond(method, url, persona, body)
    const operator = persona === OPERATOR
    // The real services refuse an operator the parties' records and the agent; the rest answers any login.
    if (operator && STORY_ONLY.some((pattern) => pattern.test(path))) return problem(403, '运维角色不能查看或操作业务单据')
    const reader = operator ? null : persona
    if (path === ANSWER_STREAM_PATH && method === 'POST') {
      return streamed(read(method, ANSWER_PATH, reader, body), pieceDelay, init?.signal)
    }
    if (operator) return read(method, path, reader, body)
    return isAdvancing({ method, path })
      ? command(method, path, persona, body)
      : read(method, path, persona, body)
  }

  return {
    fetch: staticFetch,
    confirmOperator() {
      const marker = nextOperatorMarker()
      if (!marker) return false
      moveTo(marker.seq)
      return true
    },
    operatorPending() {
      return nextOperatorMarker() !== undefined
    },
  }
}
