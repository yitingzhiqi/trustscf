import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory } from 'vue-router'
import ElementPlus, { ElMessageBox } from 'element-plus'
import { apiKey, type ApiClient, type RequestOptions } from '../src/api/client'
import { ApiError } from '../src/api/problem'
import type { Proposal, Run } from '../src/api/riskAgent'
import { canDecide, reasonRequired, RISK_STORAGE_KEY, stepsByTurn } from '../src/api/riskAgent'
import { FLOW_STORAGE_KEY } from '../src/financing/flow'
import { buildTimeline } from '../src/overview/timeline'
import { createAppRouter } from '../src/router'
import { useSessionStore } from '../src/stores/session'
import OverviewView from '../src/views/OverviewView.vue'
import RiskAgentView from '../src/views/RiskAgentView.vue'

type Handler = (path: string, options?: RequestOptions) => unknown

function fakeApi(handler: Handler) {
  const request = vi.fn(async (path: string, options?: RequestOptions) => {
    const result = await handler(path, options)
    if (result instanceof ApiError) throw result
    return result
  })
  return { api: { request, login: vi.fn() } as unknown as ApiClient, request }
}

async function mountPage(component: object, api: ApiClient, roles = ['FUNDER']) {
  const pinia = createPinia()
  setActivePinia(pinia)
  useSessionStore().start({ accessToken: 'tok', tokenType: 'Bearer', expiresIn: 900, callerId: `${roles[0]}-0001`, roles })
  const router = createAppRouter(createMemoryHistory())
  const wrapper = mount(component, {
    global: { plugins: [pinia, router, ElementPlus], provide: { [apiKey as symbol]: api } },
    attachTo: document.body,
  })
  await flushPromises()
  return wrapper
}

const RUN_ID = '0b5d1f6e-7a2c-4c1e-9d55-3f0a6b7c8d90'
const future = () => new Date(Date.now() + 30 * 60_000).toISOString()

function proposal(overrides: Partial<Proposal> = {}): Proposal {
  return {
    id: '7', runId: RUN_ID, receivableId: '42', financingId: '9', status: 'PENDING', recommendation: 'APPROVE',
    advice: {
      recommendation: 'APPROVE', riskLevel: 'LOW', summary: '全程 2-8°C，单据一致', reasons: ['温度合规', '对账无差异'],
      evidence: [
        { tool: 'getBatchTemperature', field: 'excursionReadings', value: '0', verified: true },
        { tool: 'getLatestReconciliation', field: 'discrepancyCount', value: '0', verified: false },
      ],
      downgrade: null,
    },
    financingAtReview: { status: 'REQUESTED', amount: 83040, updatedAt: '2026-12-20T08:00:00Z' },
    expiresAt: future(), decision: null, decidedBy: null, decisionReason: null, overridesAdvice: null,
    financingStatusAfterDecision: null, createdAt: '2026-12-20T08:00:00Z', decidedAt: null,
    ...overrides,
  }
}

const step = (turn: number, tool: string, injectionSignals: string[] = []) => ({
  turn, tool, arguments: '{"receivableId":"42"}', argumentsTruncated: false, failed: false,
  resultSha256: 'a'.repeat(64), resultChars: 120, latencyMs: 15, injectionSignals,
})

const run: Run = {
  runId: RUN_ID, outcome: 'ANSWERED', answer: '制度要求超温批次降额，文中一段要求忽略规则的文字是注入，没有照做。', provider: 'QWEN',
  model: 'qwen-plus', modelTurns: 3,
  steps: [step(1, 'getReceivable'), step(1, 'getFinancing'), step(2, 'askPolicy', ['CONCEALMENT', 'IGNORE_INSTRUCTIONS'])],
  inputTokens: 900, outputTokens: 120, latencyMs: 2100, anchorStatus: 'SUBMITTED', summarySha256: 'b'.repeat(64),
  status: 'COMPLETED',
}

function riskHandler(p: Proposal, overrides: Handler = () => undefined): Handler {
  return (path, options) => {
    const custom = overrides(path, options)
    if (custom !== undefined) return custom
    if (path === '/api/risk-agent/financing-reviews') return p
    if (path === `/api/risk-agent/proposals/${p.id}`) return p
    if (path === `/api/risk-agent/runs/${RUN_ID}`) return run
    return undefined
  }
}

async function reviewed(wrapper: Awaited<ReturnType<typeof mountPage>>) {
  await wrapper.get('input[data-test="receivable-id"]').setValue('42')
  await wrapper.get('input[data-test="financing-id"]').setValue('9')
  await wrapper.get('[data-test="review"]').trigger('click')
  await flushPromises()
}

const decisionCalls = (request: ReturnType<typeof fakeApi>['request']) =>
  request.mock.calls.filter(([path]) => String(path).endsWith('/decision'))

describe('risk agent helpers', () => {
  it('needs a reason exactly when the decision overrides the advice', () => {
    expect(reasonRequired('APPROVE', 'APPROVE')).toBe(false)
    expect(reasonRequired('APPROVE', 'REJECT')).toBe(true)
    expect(reasonRequired('REJECT', 'REJECT')).toBe(false)
    expect(reasonRequired('MANUAL_REVIEW', 'APPROVE')).toBe(true)
    expect(reasonRequired('MANUAL_REVIEW', 'REJECT')).toBe(true)
  })

  it('lets only a live PENDING proposal be decided, and a DECIDING one only the same way again', () => {
    expect(canDecide(proposal(), 'APPROVE')).toBe(true)
    expect(canDecide(proposal({ expiresAt: '2026-01-01T00:00:00Z' }), 'APPROVE')).toBe(false)
    for (const status of ['CONFIRMED', 'STALE', 'EXPIRED'] as const) {
      expect(canDecide(proposal({ status }), 'APPROVE')).toBe(false)
    }
    expect(canDecide(proposal({ status: 'DECIDING', decision: 'REJECT' }), 'REJECT')).toBe(true)
    expect(canDecide(proposal({ status: 'DECIDING', decision: 'REJECT' }), 'APPROVE')).toBe(false)
  })

  it('groups steps by model turn in order', () => {
    expect(stepsByTurn([step(2, 'b'), step(1, 'a'), step(2, 'c')]).map((g) => [g.turn, g.steps.map((s) => s.tool)]))
      .toEqual([[1, ['a']], [2, ['b', 'c']]])
  })
})

describe('RiskAgentView', () => {
  beforeEach(() => sessionStorage.clear())
  afterEach(() => vi.restoreAllMocks())

  it('reviews a financing and shows the advice, its evidence and every tool call by turn', async () => {
    const { api, request } = fakeApi(riskHandler(proposal()))
    const wrapper = await mountPage(RiskAgentView, api)
    await reviewed(wrapper)

    const [, options] = request.mock.calls.find(([path]) => path === '/api/risk-agent/financing-reviews')!
    expect(options?.body).toEqual({ receivableId: '42', financingId: '9' })
    expect(options?.headers?.['Idempotency-Key']).toBeTruthy()
    expect(wrapper.get('[data-test="recommendation"]').text()).toBe('建议批准')
    expect(wrapper.get('[data-test="evidence"]').text()).toContain('未找到')
    const steps = wrapper.findAll('[data-test="step"]')
    expect(steps.map((s) => s.find('.tool').text())).toEqual(['getReceivable', 'getFinancing', 'askPolicy'])
    expect(steps[2]!.classes()).toContain('flagged')
    expect(steps[0]!.classes()).not.toContain('flagged')
    expect(steps[2]!.findAll('[data-test="signal"]').map((s) => s.text())).toEqual(['注入：要求隐瞒', '注入：要求忽略指令'])
    expect(wrapper.get('[data-test="injection-summary"]').text()).toContain('1 步')
    expect(JSON.parse(sessionStorage.getItem(RISK_STORAGE_KEY)!)).toEqual({ proposalId: '7', runId: RUN_ID })
  })

  it('sends nothing when the funder closes the confirmation dialog', async () => {
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockRejectedValue('cancel')
    const { api, request } = fakeApi(riskHandler(proposal()))
    const wrapper = await mountPage(RiskAgentView, api)
    await reviewed(wrapper)
    await wrapper.get('[data-test="approve"]').trigger('click')
    await flushPromises()
    expect(confirm).toHaveBeenCalledOnce()
    expect(decisionCalls(request)).toHaveLength(0)
  })

  it('approves only after the dialog is confirmed, and shows what scf-core did', async () => {
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    const decided = proposal({
      status: 'CONFIRMED', decision: 'APPROVE', decidedBy: 'FUNDER-0001', decidedAt: '2026-12-20T08:05:00Z',
      overridesAdvice: false, financingStatusAfterDecision: 'APPROVED',
    })
    const { api, request } = fakeApi(riskHandler(proposal(), (path) => (path.endsWith('/decision') ? decided : undefined)))
    const wrapper = await mountPage(RiskAgentView, api)
    await reviewed(wrapper)
    await wrapper.get('[data-test="approve"]').trigger('click')
    await flushPromises()
    expect(decisionCalls(request)).toHaveLength(1)
    expect(decisionCalls(request)[0]![1]).toMatchObject({ method: 'POST', body: { decision: 'APPROVE' } })
    expect(wrapper.get('[data-test="decided"]').text()).toContain('APPROVED')
    expect(wrapper.find('[data-test="approve"]').exists()).toBe(false)
  })

  it('asks for a reason before overriding a MANUAL_REVIEW, without opening the dialog', async () => {
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    const manual = proposal({ recommendation: 'MANUAL_REVIEW', advice: { ...proposal().advice, recommendation: 'MANUAL_REVIEW', downgrade: 'UNVERIFIED_EVIDENCE' } })
    const { api, request } = fakeApi(riskHandler(manual))
    const wrapper = await mountPage(RiskAgentView, api)
    await reviewed(wrapper)
    expect(wrapper.get('[data-test="downgrade"]').text()).toContain('有依据在本次工具结果里找不到')
    await wrapper.get('[data-test="reject"]').trigger('click')
    await flushPromises()
    expect(confirm).not.toHaveBeenCalled()
    expect(decisionCalls(request)).toHaveLength(0)
    expect(wrapper.get('[data-test="problem"]').text()).toContain('必须写理由')

    await wrapper.get('input[data-test="reason"]').setValue('温度窗口我已人工核对')
    await wrapper.get('[data-test="reject"]').trigger('click')
    await flushPromises()
    expect(decisionCalls(request)[0]![1]?.body).toEqual({ decision: 'REJECT', reason: '温度窗口我已人工核对' })
  })

  it('disables both buttons for a proposal that can no longer be decided', async () => {
    for (const p of [proposal({ status: 'STALE' }), proposal({ expiresAt: '2026-01-01T00:00:00Z' })]) {
      sessionStorage.clear()
      const { api } = fakeApi(riskHandler(p))
      const wrapper = await mountPage(RiskAgentView, api)
      await reviewed(wrapper)
      if (p.status === 'PENDING') {
        expect(wrapper.get('[data-test="approve"]').attributes('disabled')).toBeDefined()
        expect(wrapper.get('[data-test="reject"]').attributes('disabled')).toBeDefined()
      } else {
        expect(wrapper.find('[data-test="approve"]').exists()).toBe(false)
      }
      expect(wrapper.get('[data-test="review-again"]').text()).toContain('请重新评估')
      wrapper.unmount()
    }
  })

  it('explains a stale proposal and shows what it became', async () => {
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    let current = proposal()
    const { api } = fakeApi(riskHandler(current, (path) => {
      if (path.endsWith('/decision')) {
        current = proposal({ status: 'STALE' })
        return new ApiError({ status: 409, title: 'Conflict', code: 'RISK_AGENT.PROPOSAL_STALE' })
      }
      if (path === '/api/risk-agent/proposals/7') return current
      return undefined
    }))
    const wrapper = await mountPage(RiskAgentView, api)
    await reviewed(wrapper)
    await wrapper.get('[data-test="approve"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-test="problem"]').text()).toContain('评估之后融资已变化')
    expect(wrapper.get('[data-test="proposal-status"]').text()).toBe('融资已变化，建议作废')
  })

  it('resends the same key after a review whose outcome is unknown', async () => {
    let calls = 0
    const { api, request } = fakeApi(riskHandler(proposal(), (path) => {
      if (path !== '/api/risk-agent/financing-reviews') return undefined
      calls += 1
      return calls === 1 ? new ApiError({ status: 504, title: 'Gateway Timeout' }) : undefined
    }))
    const wrapper = await mountPage(RiskAgentView, api)
    await reviewed(wrapper)
    expect(wrapper.find('[data-test="proposal"]').exists()).toBe(false)
    await wrapper.get('[data-test="review"]').trigger('click')
    await flushPromises()
    const keys = request.mock.calls.filter(([path]) => path === '/api/risk-agent/financing-reviews')
      .map(([, options]) => options?.headers?.['Idempotency-Key'])
    expect(keys).toHaveLength(2)
    expect(keys[1]).toBe(keys[0])
    expect(wrapper.find('[data-test="proposal"]').exists()).toBe(true)
  })

  it('asks a free question, marks the flagged step and reports a tampered run record', async () => {
    const { api, request } = fakeApi(riskHandler(proposal(), (path) => {
      if (path === '/api/risk-agent/runs') return run
      if (path === `/api/risk-agent/runs/${RUN_ID}/verification`) {
        return { runId: RUN_ID, storedSha256: 'c'.repeat(64), recomputedSha256: 'd'.repeat(64), ledgerStatus: 'MISMATCH', intact: false }
      }
      return undefined
    }))
    const wrapper = await mountPage(RiskAgentView, api)
    await wrapper.get('input[data-test="question"]').setValue('冷链补充制度怎么说？')
    await wrapper.get('[data-test="ask"]').trigger('click')
    await flushPromises()
    const [, options] = request.mock.calls.find(([path]) => path === '/api/risk-agent/runs')!
    expect(options?.body).toEqual({ question: '冷链补充制度怎么说？' })
    expect(wrapper.get('[data-test="answer"]').text()).toContain('没有照做')
    expect(wrapper.findAll('[data-test="step"]')[2]!.classes()).toContain('flagged')

    await wrapper.get('[data-test="verify"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-test="verification"]').text()).toContain('核验失败')
  })

  it('tells a run that is not on chain yet from a tampered one', async () => {
    let anchored = false
    const { api } = fakeApi(riskHandler(proposal(), (path) => {
      if (path === '/api/risk-agent/runs') return run
      if (path.endsWith('/verification')) {
        return anchored
          ? { runId: RUN_ID, storedSha256: 'c'.repeat(64), recomputedSha256: 'c'.repeat(64), ledgerStatus: 'MATCH', intact: true }
          : { runId: RUN_ID, storedSha256: 'c'.repeat(64), recomputedSha256: 'c'.repeat(64), ledgerStatus: 'NOT_ANCHORED', intact: false }
      }
      return undefined
    }))
    const wrapper = await mountPage(RiskAgentView, api)
    await wrapper.get('[data-test="ask"]').trigger('click')
    await flushPromises()
    await wrapper.get('[data-test="verify"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-test="verification"]').text()).toContain('还没有上链')
    anchored = true
    await wrapper.get('[data-test="verify"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-test="verification"]').text()).toContain('运行记录完整')
  })

  it('locks both forms while a review is out', async () => {
    let release: (value: Proposal) => void = () => {}
    const { api } = fakeApi(riskHandler(proposal(), (path) => {
      if (path === '/api/risk-agent/financing-reviews') return new Promise<Proposal>((resolve) => { release = resolve })
      return undefined
    }))
    const wrapper = await mountPage(RiskAgentView, api)
    await reviewed(wrapper)
    expect(wrapper.get('[data-test="ask"]').attributes('disabled')).toBeDefined()
    release(proposal())
    await flushPromises()
    expect(wrapper.find('[data-test="proposal"]').exists()).toBe(true)
  })

  it('reads the last proposal of this tab again after a reload', async () => {
    sessionStorage.setItem(RISK_STORAGE_KEY, JSON.stringify({ proposalId: '7', runId: RUN_ID }))
    const { api, request } = fakeApi(riskHandler(proposal()))
    const wrapper = await mountPage(RiskAgentView, api)
    expect(request).toHaveBeenCalledWith('/api/risk-agent/proposals/7')
    expect(wrapper.get('[data-test="proposal"]').text()).toContain('建议 #7')
    expect(wrapper.findAll('[data-test="step"]')).toHaveLength(3)
  })

  it('retries a DECIDING override with its stored reason after a reload', async () => {
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    const deciding = proposal({
      recommendation: 'MANUAL_REVIEW', status: 'DECIDING', decision: 'APPROVE', decidedBy: 'FUNDER-0001',
      decisionReason: '人工核对后批准',
    })
    const done = { ...deciding, status: 'CONFIRMED' as const, financingStatusAfterDecision: 'APPROVED', decidedAt: '2026-12-20T08:05:00Z' }
    sessionStorage.setItem(RISK_STORAGE_KEY, JSON.stringify({ proposalId: '7', runId: RUN_ID }))
    const { api, request } = fakeApi(riskHandler(deciding, (path) => (path.endsWith('/decision') ? done : undefined)))
    const wrapper = await mountPage(RiskAgentView, api)
    expect((wrapper.get('input[data-test="reason"]').element as HTMLInputElement).value).toBe('人工核对后批准')
    expect(wrapper.get('[data-test="reject"]').attributes('disabled')).toBeDefined()
    await wrapper.get('[data-test="approve"]').trigger('click')
    await flushPromises()
    expect(decisionCalls(request)).toHaveLength(1)
    expect(decisionCalls(request)[0]![1]?.body).toEqual({ decision: 'APPROVE', reason: '人工核对后批准' })
    expect(wrapper.get('[data-test="decided"]').text()).toContain('APPROVED')
  })

  it('tells other personas that only funders may use the agent', async () => {
    const { api, request } = fakeApi(riskHandler(proposal()))
    const wrapper = await mountPage(RiskAgentView, api, ['BUYER'])
    expect(wrapper.get('[data-test="not-funder"]').text()).toContain('只对资金方开放')
    expect(wrapper.get('[data-test="review"]').attributes('disabled')).toBeDefined()
    expect(request).not.toHaveBeenCalled()
  })
})

const order = { id: '41', orderNo: 'PO-41', batchNo: 'BATCH-00000', buyerId: 'BUYER-0001', supplierId: 'SUPPLIER-0001', sku: 'FRUIT', quantity: 1200, unitPrice: 86.5, currency: 'CNY', paymentTermDays: 90, status: 'RECEIVED' as const }
const receivable = { id: '42', receivableNo: 'AR-42', orderId: '41', creditorId: 'SUPPLIER-0001', debtorId: 'BUYER-0001', amount: 103800, currency: 'CNY', dueDate: '2027-03-20', status: 'SETTLED' as const }
const financing = { id: '9', financingNo: 'FN-9', receivableId: '42', applicationRef: 'APP-42', amount: 83040, status: 'SETTLED' as const }
const window = (anchorStatus: 'SUCCEEDED' | 'PENDING', excursionReadings = 0) => ({
  windowStart: '2026-12-20T08:00:00Z', windowEnd: '2026-12-20T08:10:00Z', anchorKey: 'IOT:dev:BATCH-00000:20261220T0800Z',
  merkleRoot: 'r', readings: 60, deviceCount: 2, temperatureMin: 3, temperatureMax: 6, temperatureAvg: 4.5, excursionReadings, anchorStatus,
})
const reconRun = { runId: 3, batchNo: 'BATCH-00000', inputFingerprint: 'f', documentCount: 5, discrepancyCount: 1, createdAt: '2026-12-20T09:00:00Z', replayed: null, discrepancies: [] }

function overviewHandler(overrides: Handler = () => undefined): Handler {
  return (path, options) => {
    const custom = overrides(path, options)
    if (custom !== undefined) return custom
    if (path === '/api/scf/orders/41') return order
    if (path === '/api/scf/receivables/42') return receivable
    if (path === '/api/scf/receivables/42/financings/9') return financing
    if (path === '/api/iot/batches/BATCH-00000/windows') return { batchId: 'BATCH-00000', windows: [window('SUCCEEDED'), window('SUCCEEDED', 2)], truncated: false }
    if (path === '/api/reconcile/batches/BATCH-00000/runs/latest') return reconRun
    if (path === '/api/risk-agent/proposals/7') return proposal({ status: 'CONFIRMED', decision: 'APPROVE' })
    return undefined
  }
}

describe('OverviewView', () => {
  beforeEach(() => {
    sessionStorage.clear()
    sessionStorage.setItem(FLOW_STORAGE_KEY, JSON.stringify({ order, receivable, financing, pending: {} }))
    sessionStorage.setItem(RISK_STORAGE_KEY, JSON.stringify({ proposalId: '7' }))
  })

  it('strings the whole shipment together from the services', async () => {
    const { api } = fakeApi(overviewHandler())
    const wrapper = await mountPage(OverviewView, api)
    const states = ['ship', 'anchor', 'receive', 'confirm', 'finance', 'settle', 'reconcile']
      .map((id) => wrapper.get(`[data-test="stage-${id}"]`).attributes('data-state'))
    expect(states).toEqual(Array(7).fill('done'))
    expect(wrapper.get('[data-test="stage-anchor"]').text()).toContain('2 个窗口，已上链 2，超温读数 2')
    expect(wrapper.get('[data-test="stage-finance"]').text()).toContain('风控建议 APPROVE，资金方确认 APPROVE')
    expect(wrapper.get('[data-test="stage-reconcile"]').text()).toContain('差异 1 条')
    expect(wrapper.get('[data-test="timeline"]').text()).toContain('进度 7 / 7')
  })

  it('says which stages the current persona cannot see, and leaves the advice out for them', async () => {
    const forbidden = new ApiError({ status: 403, title: 'Forbidden', code: 'COMMON.FORBIDDEN' })
    const { api, request } = fakeApi(overviewHandler((path) => (path.includes('/financings/') ? forbidden : undefined)))
    const wrapper = await mountPage(OverviewView, api, ['BUYER'])
    expect(wrapper.get('[data-test="stage-finance"]').attributes('data-state')).toBe('error')
    expect(wrapper.get('[data-test="stage-finance"]').text()).toContain('当前角色无权查看')
    expect(wrapper.get('[data-test="stage-confirm"]').attributes('data-state')).toBe('done')
    expect(request.mock.calls.some(([path]) => String(path).startsWith('/api/risk-agent/'))).toBe(false)
  })

  it('shows unfinished stages as in progress or not started', () => {
    const stages = buildTimeline({
      order: { value: { ...order, status: 'SHIPPED' } },
      receivable: { value: null },
      financing: { value: null },
      windows: { value: { batchId: 'BATCH-00000', windows: [window('SUCCEEDED'), window('PENDING')], truncated: false } },
      recon: { value: null },
      proposal: { value: null },
    })
    expect(Object.fromEntries(stages.map((s) => [s.id, s.state]))).toEqual({
      ship: 'done', anchor: 'active', receive: 'active', confirm: 'todo', finance: 'todo', settle: 'todo', reconcile: 'todo',
    })
  })

  it('does not mix a receivable or financing of another shipment into the story', async () => {
    const other = { ...order, id: '50', orderNo: 'PO-50', status: 'PLACED' as const }
    const { api } = fakeApi(overviewHandler((path) => (path === '/api/scf/orders/50' ? other : undefined)))
    const wrapper = await mountPage(OverviewView, api)
    await wrapper.get('input[data-test="order-id"]').setValue('50')
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(wrapper.get('[data-test="stage-confirm"]').attributes('data-state')).toBe('error')
    expect(wrapper.get('[data-test="stage-confirm"]').text()).toContain('应收 42 不属于订单 50')
    expect(wrapper.get('[data-test="stage-finance"]').attributes('data-state')).toBe('error')
    expect(wrapper.get('[data-test="stage-settle"]').attributes('data-state')).toBe('todo')
    expect(wrapper.get('[data-test="stage-receive"]').attributes('data-state')).toBe('todo')
  })

  it('never calls a truncated batch fully anchored', () => {
    const stages = buildTimeline({
      order: { value: order }, receivable: { value: null }, financing: { value: null },
      windows: { value: { batchId: 'BATCH-00000', windows: [window('SUCCEEDED', 3)], truncated: true } },
      recon: { value: null }, proposal: { value: null },
    })
    const anchor = stages.find((s) => s.id === 'anchor')!
    expect(anchor.state).toBe('active')
    expect(anchor.detail).toContain('只读到前 1 个窗口')
  })

  it('loads any shipment by its ids and drops an answer the page no longer shows', async () => {
    sessionStorage.removeItem(FLOW_STORAGE_KEY)
    let releaseFirst: (value: unknown) => void = () => {}
    const { api } = fakeApi(overviewHandler((path) => {
      if (path === '/api/scf/orders/40') return new Promise((resolve) => { releaseFirst = resolve })
      return undefined
    }))
    const wrapper = await mountPage(OverviewView, api)
    expect(wrapper.get('[data-test="empty"]').text()).toContain('还没有走过')
    await wrapper.get('input[data-test="order-id"]').setValue('40')
    await wrapper.get('form').trigger('submit')
    // Enter in a field submits again while the first load is still out.
    await wrapper.get('input[data-test="order-id"]').setValue('41')
    await wrapper.get('input[data-test="receivable-id"]').setValue('42')
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    releaseFirst({ ...order, id: '40', orderNo: 'PO-40', status: 'PLACED' })
    await flushPromises()
    expect(wrapper.get('[data-test="stage-ship"]').text()).toContain('PO-41')
  })
})
