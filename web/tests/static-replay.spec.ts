import { describe, expect, it } from 'vitest'
import { createApiClient } from '../src/api/client'
import { knowledge } from '../src/api/knowledge'
import { ApiError } from '../src/api/problem'
import {
  createStaticBackend, CURSOR_KEY, NOT_RECORDED_CODE, shiftExpiry, type Fixtures, type RecordedExchange,
} from '../src/static/replay'
import { memoryStorage } from '../src/static/storage'

const AT = Date.parse('2026-12-20T10:00:00Z')

let seq = 0
function ex(partial: Partial<RecordedExchange> & Pick<RecordedExchange, 'method' | 'path'>): RecordedExchange {
  return {
    seq: seq++, persona: 'BUYER', requestBody: null, status: 200, contentType: 'application/json', body: '{}', at: AT,
    ...partial,
  }
}

function story(): Fixtures {
  seq = 0
  return {
    recordedAt: '2026-12-20T10:00:00.000Z',
    personas: {
      BUYER: { callerId: 'BUYER-0001', roles: ['BUYER'] },
      SUPPLIER: { callerId: 'SUPPLIER-0001', roles: ['SUPPLIER'] },
      FUNDER: { callerId: 'FUNDER-0001', roles: ['FUNDER'] },
    },
    exchanges: [
      ex({ method: 'POST', path: '/api/scf/orders', requestBody: '{"batchNo":"BATCH-00000"}', body: '{"id":"o1","status":"PLACED"}' }),
      ex({ method: 'GET', path: '/api/scf/orders/o1', body: '{"id":"o1","status":"PLACED"}' }),
      ex({ method: 'POST', path: '/api/scf/orders/o1/shipment', status: 403, body: '{"status":403,"title":"Forbidden"}' }),
      ex({ method: 'POST', path: '/api/scf/orders/o1/shipment', persona: 'SUPPLIER', body: '{"id":"o1","status":"SHIPPED"}' }),
      ex({ method: 'GET', path: '/api/scf/orders/o1', persona: 'SUPPLIER', body: '{"id":"o1","status":"SHIPPED"}' }),
      ex({ method: 'POST', path: '/api/scf/financings/f1/payout', persona: 'FUNDER',
        body: '{"id":"c1","expiresAt":"2026-12-20T10:10:00Z"}' }),
      ex({ method: 'GET', path: '/api/scf/financings/f1', persona: 'FUNDER', body: '{"status":"AWAITING_OPERATOR"}' }),
      ex({ method: 'MARK', path: '', persona: null, marker: 'operator-confirmation' }),
      ex({ method: 'GET', path: '/api/scf/financings/f1', persona: 'FUNDER', body: '{"status":"DISBURSED"}' }),
      ex({ method: 'POST', path: '/api/knowledge/answer', requestBody: '{"question":"单价？"}', body: '{"answer":"12 元"}' }),
      ex({ method: 'POST', path: '/api/risk-agent/financing-reviews', persona: 'FUNDER',
        body: '{"id":"7","status":"PENDING","advice":{"recommendation":"APPROVE"}}' }),
      ex({ method: 'POST', path: '/api/risk-agent/proposals/7/decision', persona: 'FUNDER',
        requestBody: '{"decision":"APPROVE","reason":"ok"}', body: '{"id":"7","status":"CONFIRMED"}' }),
      ex({ method: 'GET', path: '/api/risk-agent/proposals/7', persona: 'FUNDER', body: '{"id":"7","status":"CONFIRMED"}' }),
      ex({ method: 'GET', path: '/api/scf/receivables/r9', persona: 'FUNDER', body: '{"id":"r9","status":"SETTLED"}' }),
    ],
  }
}

function client(fetch: typeof globalThis.fetch, token: () => string | null) {
  return createApiClient({ token, onUnauthorized: () => {}, fetch })
}

async function as(backend: ReturnType<typeof createStaticBackend>, persona: 'BUYER' | 'SUPPLIER' | 'FUNDER' | 'OPERATOR') {
  const login = await client(backend.fetch, () => null).login(persona)
  return client(backend.fetch, () => login.accessToken)
}

async function problemOf(call: Promise<unknown>) {
  try {
    await call
  } catch (e) {
    return (e as ApiError).problem
  }
  throw new Error('expected a problem')
}

describe('static demo replay (T607)', () => {
  it('logs in the recorded personas without a gateway', async () => {
    const backend = createStaticBackend(story())
    const login = await client(backend.fetch, () => null).login('SUPPLIER')
    expect(login.callerId).toBe('SUPPLIER-0001')
    expect(login.roles).toEqual(['SUPPLIER'])
    expect(login.accessToken).not.toMatch(/^eyJ/)
  })

  it('lets the operator into the sample admin data and nobody else, and never into the story', async () => {
    const backend = createStaticBackend(story())
    const buyer = await as(backend, 'BUYER')
    await buyer.request('/api/scf/orders', { method: 'POST', body: { batchNo: 'BATCH-00000' } })
    const operator = await as(backend, 'OPERATOR')
    for (const path of ['/api/llm-gateway/ops/usage?from=2026-12-01&to=2026-12-07', '/api/ledger/ops/messages', '/api/scf/ops/outbox']) {
      expect((await problemOf(buyer.request(path))).status, path).toBe(403)
      await operator.request(path)
    }
    expect((await problemOf(operator.request('/api/scf/orders/o1'))).status).toBe(403)
    // Handling a message is not a step of the story.
    await operator.request('/api/scf/ops/outbox/90000000000000342/replay', { method: 'POST' })
    expect(await buyer.request('/api/scf/orders/o1')).toEqual({ id: 'o1', status: 'PLACED' })
  })

  it('refuses calls without a login, like the gateway', async () => {
    const backend = createStaticBackend(story())
    const problem = await problemOf(client(backend.fetch, () => null).request('/api/scf/orders/o1'))
    expect(problem.status).toBe(401)
  })

  it('answers reads with the state the visitor has reached, not the end of the recording', async () => {
    const backend = createStaticBackend(story())
    const buyer = await as(backend, 'BUYER')
    await buyer.request('/api/scf/orders', { method: 'POST', body: { batchNo: 'BATCH-00000' } })
    expect(await buyer.request('/api/scf/orders/o1')).toEqual({ id: 'o1', status: 'PLACED' })

    const supplier = await as(backend, 'SUPPLIER')
    await supplier.request('/api/scf/orders/o1/shipment', { method: 'POST' })
    expect(await supplier.request('/api/scf/orders/o1')).toEqual({ id: 'o1', status: 'SHIPPED' })
    // The buyer's read of the same order follows the story too: the supplier's later answer is newer.
    expect(await buyer.request('/api/scf/orders/o1')).toEqual({ id: 'o1', status: 'SHIPPED' })
  })

  it('gives the wrong party the recorded 403 and does not move the story on', async () => {
    const backend = createStaticBackend(story())
    const buyer = await as(backend, 'BUYER')
    await buyer.request('/api/scf/orders', { method: 'POST', body: { batchNo: 'BATCH-00000' } })
    const refused = await problemOf(buyer.request('/api/scf/orders/o1/shipment', { method: 'POST' }))
    expect(refused.status).toBe(403)
    // Trying again as the buyer still fails; the supplier's ship still works.
    expect((await problemOf(buyer.request('/api/scf/orders/o1/shipment', { method: 'POST' }))).status).toBe(403)
    const supplier = await as(backend, 'SUPPLIER')
    expect(await supplier.request('/api/scf/orders/o1/shipment', { method: 'POST' }))
      .toEqual({ id: 'o1', status: 'SHIPPED' })
  })

  it('says so when a persona tries a step the recording has only for another party', async () => {
    const backend = createStaticBackend(story())
    const supplier = await as(backend, 'SUPPLIER')
    const problem = await problemOf(supplier.request('/api/scf/orders', { method: 'POST', body: { batchNo: 'BATCH-00000' } }))
    expect(problem.code).toBe(NOT_RECORDED_CODE)
    expect(problem.title).toContain('当前身份')
  })

  it('waits for the operator: the payout stays pending until the confirmation is played', async () => {
    const backend = createStaticBackend(story())
    const buyer = await as(backend, 'BUYER')
    await buyer.request('/api/scf/orders', { method: 'POST', body: { batchNo: 'BATCH-00000' } })
    const supplier = await as(backend, 'SUPPLIER')
    await supplier.request('/api/scf/orders/o1/shipment', { method: 'POST' })
    const funder = await as(backend, 'FUNDER')
    expect(backend.operatorPending()).toBe(false)
    await funder.request('/api/scf/financings/f1/payout', { method: 'POST' })
    expect(backend.operatorPending()).toBe(true)
    expect(await funder.request('/api/scf/financings/f1')).toEqual({ status: 'AWAITING_OPERATOR' })
    expect(backend.confirmOperator()).toBe(true)
    expect(backend.operatorPending()).toBe(false)
    expect(await funder.request('/api/scf/financings/f1')).toEqual({ status: 'DISBURSED' })
    expect(backend.confirmOperator()).toBe(false)
  })

  it('moves expiry times forward, so a replayed confirmation is still valid', async () => {
    const later = AT + 3 * 24 * 3600_000
    const backend = createStaticBackend(story(), () => later)
    const buyer = await as(backend, 'BUYER')
    await buyer.request('/api/scf/orders', { method: 'POST', body: { batchNo: 'BATCH-00000' } })
    const supplier = await as(backend, 'SUPPLIER')
    await supplier.request('/api/scf/orders/o1/shipment', { method: 'POST' })
    const funder = await as(backend, 'FUNDER')
    const confirmation = await funder.request<{ expiresAt: string }>('/api/scf/financings/f1/payout', { method: 'POST' })
    expect(Date.parse(confirmation.expiresAt)).toBe(later + 10 * 60_000)
    expect(shiftExpiry('{"expiresAt":"not a time"}', 1000)).toBe('{"expiresAt":"not a time"}')
  })

  it('answers only the recorded wording of a question', async () => {
    const backend = createStaticBackend(story())
    const buyer = await as(backend, 'BUYER')
    expect(await buyer.request('/api/knowledge/answer', { method: 'POST', body: { question: '单价？' } }))
      .toEqual({ answer: '12 元' })
    const other = await problemOf(buyer.request('/api/knowledge/answer', { method: 'POST', body: { question: '别的？' } }))
    expect(other.code).toBe(NOT_RECORDED_CODE)
    expect(other.title).toContain('示例问题')
    const unknown = await problemOf(buyer.request('/api/iot/batches/X/windows'))
    expect(unknown.status).toBe(404)
    expect(unknown.code).toBe(NOT_RECORDED_CODE)
  })

  it('plays a recorded answer back as a stream', async () => {
    const fixtures = story()
    const answers = [
      { question: '温度？', body: { answered: true, answer: '单价 12 元😀[1]' } },
      { question: '保险？', body: { answered: false, answer: '无法回答' } },
    ]
    for (const { question, body } of answers) {
      fixtures.exchanges.push(ex({ method: 'POST', path: '/api/knowledge/answer',
        requestBody: JSON.stringify({ question }), body: JSON.stringify(body) }))
    }
    const buyer = await as(createStaticBackend(fixtures, Date.now, null, 0), 'BUYER')
    const pieces: string[] = []
    const answer = await knowledge.answer(buyer, '温度？', undefined, (p) => pieces.push(p))
    expect(answer).toEqual(answers[0]!.body)
    expect(pieces.length).toBeGreaterThan(2)
    expect(pieces.join('')).toBe(answers[0]!.body.answer)

    pieces.length = 0
    expect(await knowledge.answer(buyer, '保险？', undefined, (p) => pieces.push(p))).toEqual(answers[1]!.body)
    expect(pieces).toEqual([])

    const other = await problemOf(knowledge.answer(buyer, '别的？', undefined, () => {}))
    expect(other.title).toContain('示例问题')

    const leaving = new AbortController()
    const left = problemOf(knowledge.answer(buyer, '温度？', undefined, () => leaving.abort(), leaving.signal))
    expect((await left).title).toContain('连接中断')
  })

  it('starts the story again when the first command is sent after the end', async () => {
    const backend = createStaticBackend(story())
    const buyer = await as(backend, 'BUYER')
    await buyer.request('/api/scf/orders', { method: 'POST', body: { batchNo: 'BATCH-00000' } })
    const supplier = await as(backend, 'SUPPLIER')
    await supplier.request('/api/scf/orders/o1/shipment', { method: 'POST' })
    await buyer.request('/api/scf/orders', { method: 'POST', body: { batchNo: 'BATCH-00000' } })
    expect(await buyer.request('/api/scf/orders/o1')).toEqual({ id: 'o1', status: 'PLACED' })
  })

  it('keeps its place across a reload of the tab', async () => {
    const storage = memoryStorage()
    const first = createStaticBackend(story(), Date.now, storage)
    const buyer = await as(first, 'BUYER')
    await buyer.request('/api/scf/orders', { method: 'POST', body: { batchNo: 'BATCH-00000' } })
    const supplier = await as(first, 'SUPPLIER')
    await supplier.request('/api/scf/orders/o1/shipment', { method: 'POST' })
    expect(storage.getItem(CURSOR_KEY)).not.toBeNull()

    const reloaded = createStaticBackend(story(), Date.now, storage)
    const again = await as(reloaded, 'SUPPLIER')
    expect(await again.request('/api/scf/orders/o1')).toEqual({ id: 'o1', status: 'SHIPPED' })
  })

  it('never shows a future state: a read with nothing recorded yet comes from the command that made the record', async () => {
    const backend = createStaticBackend(story())
    const buyer = await as(backend, 'BUYER')
    // Before the order exists: the only recorded answer is from later in the story.
    const early = await problemOf(buyer.request('/api/scf/receivables/r9'))
    expect(early.status).toBe(404)
    expect(early.code).toBe(NOT_RECORDED_CODE)

    await buyer.request('/api/scf/orders', { method: 'POST', body: { batchNo: 'BATCH-00000' } })
    const supplier = await as(backend, 'SUPPLIER')
    await supplier.request('/api/scf/orders/o1/shipment', { method: 'POST' })
    const funder = await as(backend, 'FUNDER')
    await funder.request('/api/scf/financings/f1/payout', { method: 'POST' })
    backend.confirmOperator()
    await funder.request('/api/risk-agent/financing-reviews', { method: 'POST' })
    // Reloading the advice before the funder decides: pending, as the review returned it, not the later CONFIRMED.
    expect(await funder.request('/api/risk-agent/proposals/7')).toEqual({
      id: '7', status: 'PENDING', advice: { recommendation: 'APPROVE' },
    })
    await funder.request('/api/risk-agent/proposals/7/decision', { method: 'POST', body: { decision: 'APPROVE', reason: 'ok' } })
    expect(await funder.request('/api/risk-agent/proposals/7')).toEqual({ id: '7', status: 'CONFIRMED' })
  })

  it('refuses a command whose body was not recorded instead of replaying another outcome', async () => {
    const backend = createStaticBackend(story())
    const buyer = await as(backend, 'BUYER')
    await buyer.request('/api/scf/orders', { method: 'POST', body: { batchNo: 'BATCH-00000' } })
    const supplier = await as(backend, 'SUPPLIER')
    await supplier.request('/api/scf/orders/o1/shipment', { method: 'POST' })
    const funder = await as(backend, 'FUNDER')
    await funder.request('/api/scf/financings/f1/payout', { method: 'POST' })
    backend.confirmOperator()
    await funder.request('/api/risk-agent/financing-reviews', { method: 'POST' })
    const rejected = await problemOf(funder.request('/api/risk-agent/proposals/7/decision', {
      method: 'POST', body: { decision: 'REJECT', reason: 'no' },
    }))
    expect(rejected.code).toBe(NOT_RECORDED_CODE)
    expect(rejected.title).toContain('默认操作')
    // Nothing moved: the advice is still pending.
    expect(await funder.request<{ status: string }>('/api/risk-agent/proposals/7')).toMatchObject({ status: 'PENDING' })
    // An edited order is refused the same way.
    const edited = await problemOf(buyer.request('/api/scf/orders', { method: 'POST', body: { batchNo: 'BATCH-00001' } }))
    expect(edited.code).toBe(NOT_RECORDED_CODE)
  })

  it('memory storage behaves like sessionStorage', () => {
    const storage = memoryStorage()
    storage.setItem('a', '1')
    expect(storage.getItem('a')).toBe('1')
    expect(storage.length).toBe(1)
    expect(storage.key(0)).toBe('a')
    storage.removeItem('a')
    expect(storage.getItem('a')).toBeNull()
  })
})
