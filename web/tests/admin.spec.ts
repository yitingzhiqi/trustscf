import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus, { ElMessageBox } from 'element-plus'
import {
  admin, adviceFor, amount, hitRate, lastDays, PAGE_SIZE, percent, rangeDays, sumCache, type CacheItem, type UsageItem,
} from '../src/api/admin'
import { apiKey, createApiClient, type ApiClient, type RequestOptions } from '../src/api/client'
import { ApiError } from '../src/api/problem'
import { createStaticAdmin } from '../src/static/admin'
import { useSessionStore } from '../src/stores/session'
import AdminView from '../src/views/AdminView.vue'

const usageItem = (overrides: Partial<UsageItem> = {}): UsageItem => ({
  date: '2026-12-21', callerId: 'knowledge', provider: 'qwen', model: 'qwen-plus', currency: 'CNY', requests: 12,
  cacheHits: 3, failures: 0, promptTokens: 12000, completionTokens: 900, totalTokens: 12900, cost: '0.01140000',
  savedCost: '0.00380000', priceMissingRequests: 0, usageMissingRequests: 0, ...overrides,
})
const cacheItem = (overrides: Partial<CacheItem> = {}): CacheItem => ({
  callerId: 'knowledge', endpoint: 'chat', provider: 'qwen', model: 'qwen-plus', requests: 12, hits: 3, semanticHits: 1, misses: 6,
  skipped: 2, bypassed: 1, unavailable: 0, disabled: 0, savedTokens: 3225, ...overrides,
})
const ledgerMessage = (messageId: number, overrides = {}) => ({
  messageId, kind: 'STATE_CHANGE', businessKey: `RCV-${messageId}`, hash: null, from: 'CREATED', to: 'CONFIRMED',
  status: 'DEAD', attempts: 10, lastErrorCode: 'LEDGER.CHAIN_UNAVAILABLE', createdAt: '2026-12-21T08:00:00Z', ...overrides,
})
const outboxMessage = (id: string) => ({
  id, type: 'ANCHOR', businessKey: 'recon:B:ORDER:1', hash: 'ab'.repeat(32), from: null, to: null, status: 'FAILED',
  attempts: 1, lastErrorCode: 'LEDGER.HASH_CONFLICT', createdAt: '2026-12-21T09:00:00Z',
})

type Handler = (path: string, options?: RequestOptions) => unknown

/** Answers the page's first reads; a test overrides what it is about. */
function fakeApi(override: Handler = () => undefined) {
  const request = vi.fn(async (path: string, options?: RequestOptions) => {
    const custom = await override(path, options)
    if (custom instanceof ApiError) throw custom
    if (custom !== undefined) return custom
    if (path.startsWith('/api/llm-gateway/ops/usage')) {
      return { from: '', to: '', callerId: null, items: [usageItem()],
        totals: [{ currency: 'CNY', requests: 12, cost: '0.01140000', savedCost: '0.00380000' }] }
    }
    if (path.startsWith('/api/llm-gateway/ops/cache')) return { from: '', to: '', items: [cacheItem()] }
    if (path.startsWith('/api/ledger/ops/messages?')) return [ledgerMessage(7)]
    if (path.startsWith('/api/scf/ops/outbox?')) return [outboxMessage('9007199254740995')]
    throw new Error(`unexpected ${path}`)
  })
  return { api: { request, login: vi.fn() } as unknown as ApiClient, request }
}

async function mountPage(api: ApiClient, role = 'OPERATOR') {
  const pinia = createPinia()
  setActivePinia(pinia)
  useSessionStore().start({ accessToken: 'tok', tokenType: 'Bearer', expiresIn: 900, callerId: `${role}-0001`, roles: [role] })
  const wrapper = mount(AdminView, {
    global: { plugins: [pinia, ElementPlus], provide: { [apiKey as symbol]: api } },
    attachTo: document.body,
  })
  await flushPromises()
  return wrapper
}

async function openMessages(api: ApiClient) {
  const wrapper = await mountPage(api)
  await wrapper.get('#tab-messages').trigger('click')
  await flushPromises()
  return wrapper
}

const posts = (request: ReturnType<typeof fakeApi>['request']) =>
  request.mock.calls.filter(([, options]) => options?.method === 'POST')

describe('admin helpers', () => {
  it('shows exact amounts without going through a float', () => {
    expect(amount('0.01140000', 'CNY')).toBe('0.0114 CNY')
    expect(amount('12.00000000', 'USD')).toBe('12.00 USD')
    expect(amount('90071992547409.93000001', 'CNY')).toBe('90071992547409.93000001 CNY')
    expect(amount(null, 'CNY')).toBe('未知')
  })

  it('counts only looked-up requests in the hit rate', () => {
    expect(hitRate(cacheItem())).toBeCloseTo(1 / 3)
    expect(percent(hitRate(cacheItem({ hits: 0, misses: 0 })))).toBe('—')
    expect(sumCache([cacheItem(), cacheItem({ hits: 1 })])).toMatchObject({ hits: 4, semanticHits: 2, misses: 12, savedTokens: 6450 })
  })

  it('uses UTC days, both ends included', () => {
    expect(lastDays(7, Date.parse('2026-12-22T23:30:00Z'))).toEqual(['2026-12-16', '2026-12-22'])
    expect(rangeDays('2026-12-01', '2026-12-31')).toBe(31)
  })

  it('does not suggest replaying what a replay cannot change', () => {
    expect(adviceFor({ source: 'ledger', status: 'FAILED', errorCode: 'LEDGER.HASH_CONFLICT' })).toContain('丢弃')
    expect(adviceFor({ source: 'ledger', status: 'DEAD', errorCode: 'LEDGER.CHAIN_UNAVAILABLE' })).toContain('重放')
    expect(adviceFor({ source: 'scf-core', status: 'FAILED', errorCode: 'LEDGER.HASH_CONFLICT' })).toContain('ledger')
  })
})

describe('AdminView', () => {
  beforeEach(() => sessionStorage.clear())
  afterEach(() => {
    document.body.innerHTML = ''
    vi.restoreAllMocks()
  })

  it('asks nothing and explains itself to anyone but an operator', async () => {
    const { api, request } = fakeApi()
    const wrapper = await mountPage(api, 'FUNDER')
    expect(wrapper.find('[data-test="not-operator"]').exists()).toBe(true)
    expect(request).not.toHaveBeenCalled()
  })

  it('shows usage and cache of the last seven days', async () => {
    const { api, request } = fakeApi()
    const wrapper = await mountPage(api)
    const [from, to] = lastDays(7)
    expect(request).toHaveBeenCalledWith(`/api/llm-gateway/ops/usage?from=${from}&to=${to}`)
    expect(wrapper.get('[data-test="totals"]').text()).toContain('0.0114 CNY')
    expect(wrapper.get('[data-test="usage-table"]').text()).toContain('qwen/qwen-plus')
    expect(wrapper.get('[data-test="cache-table"]').text()).toContain('33.3%')
    expect(wrapper.find('[data-test="sample-data"]').exists()).toBe(false)
  })

  it('marks incomplete costs and failed requests', async () => {
    const { api } = fakeApi((path) => path.includes('/ops/usage')
      ? { from: '', to: '', callerId: null, totals: [], items: [
          usageItem({ cost: null, usageMissingRequests: 2 }),
          usageItem({ provider: null, model: null, currency: null, failures: 12, cost: '0.00000000' }),
        ] }
      : undefined)
    const text = (await mountPage(api)).get('[data-test="usage-table"]').text()
    expect(text).toContain('未知')
    expect(text).toContain('不完整')
    expect(text).toContain('无（请求失败）')
  })

  it('shows why the reports are missing', async () => {
    const { api } = fakeApi((path) => path.includes('/ops/usage')
      ? new ApiError({ status: 404, title: 'Not Found', code: 'COMMON.NOT_FOUND', detail: 'Usage billing is disabled' })
      : undefined)
    const wrapper = await mountPage(api)
    expect(wrapper.get('[data-test="problem"]').text()).toContain('Usage billing is disabled')
    expect(wrapper.find('[data-test="usage-table"]').exists()).toBe(false)
  })

  it('lists both services and keeps one when the other is down', async () => {
    const { api } = fakeApi()
    const both = (await openMessages(api)).get('[data-test="messages-table"]').text()
    expect(both).toContain('RCV-7')
    expect(both).toContain('9007199254740995')
    document.body.innerHTML = ''

    const down = fakeApi((path) => path.startsWith('/api/scf/') ? new ApiError({ status: 503, title: 'Service Unavailable' }) : undefined)
    const wrapper = await openMessages(down.api)
    expect(wrapper.get('[data-test="problem"]').text()).toContain('scf-core')
    expect(wrapper.get('[data-test="messages-table"]').text()).toContain('RCV-7')
  })

  it('pages with the last id of each service', async () => {
    const { api, request } = fakeApi((path) => {
      if (path.startsWith('/api/llm-gateway/')) return undefined
      if (path.startsWith('/api/scf/')) return []
      if (path.includes('afterId=0&')) return Array.from({ length: PAGE_SIZE }, (_, i) => ledgerMessage(i + 1))
      return [ledgerMessage(99)]
    })
    const wrapper = await openMessages(api)
    await wrapper.get('[data-test="more"]').trigger('click')
    await flushPromises()
    expect(request).toHaveBeenLastCalledWith(`/api/ledger/ops/messages?afterId=${PAGE_SIZE}&limit=${PAGE_SIZE}`)
    expect(wrapper.get('[data-test="messages-table"]').text()).toContain('RCV-99')
    expect(wrapper.find('[data-test="more"]').exists()).toBe(false)
  })

  it('replays with one click and reloads the list', async () => {
    let handled = false
    const { api, request } = fakeApi((path, options) => {
      if (options?.method === 'POST') {
        handled = true
        return { message: ledgerMessage(7, { status: 'SUCCEEDED' }), lastError: null, actions: [] }
      }
      return handled && path.startsWith('/api/ledger/') ? [] : undefined
    })
    const wrapper = await openMessages(api)
    await wrapper.get('[data-test="replay"]').trigger('click')
    await flushPromises()
    expect(posts(request)).toEqual([['/api/ledger/ops/messages/7/replay', { method: 'POST' }]])
    expect(wrapper.get('[data-test="messages-table"]').text()).not.toContain('RCV-7')
  })

  it('does not call a replay that failed again a success', async () => {
    const { api } = fakeApi((_path, options) => options?.method === 'POST'
      ? { message: ledgerMessage(7, { status: 'FAILED', lastErrorCode: 'LEDGER.STATE_MISMATCH' }), lastError: null, actions: [] }
      : undefined)
    const wrapper = await openMessages(api)
    await wrapper.get('[data-test="replay"]').trigger('click')
    await flushPromises()
    const toast = document.querySelector('.el-message--warning')
    expect(toast?.textContent).toContain('重放后仍是 FAILED')
  })

  it('discards only after a confirmed reason', async () => {
    const { api, request } = fakeApi((_path, options) => options?.method === 'POST'
      ? { message: ledgerMessage(7, { status: 'DISCARDED' }), lastError: null, actions: [] }
      : undefined)
    const wrapper = await openMessages(api)
    const prompt = vi.spyOn(ElMessageBox, 'prompt').mockRejectedValueOnce('cancel')
    await wrapper.get('[data-test="discard"]').trigger('click')
    await flushPromises()
    expect(posts(request)).toEqual([])

    prompt.mockResolvedValueOnce({ value: ' 重复录入 ', action: 'confirm' } as never)
    await wrapper.get('[data-test="discard"]').trigger('click')
    await flushPromises()
    expect(posts(request)).toEqual([
      ['/api/ledger/ops/messages/7/discard', { method: 'POST', body: { reason: '重复录入' } }],
    ])
    const validate = (prompt.mock.calls[0]![2] as { inputValidator: (v: string) => boolean | string }).inputValidator
    expect(validate('  ')).not.toBe(true)
    expect(validate('x'.repeat(201))).not.toBe(true)
  })

  it('shows the reason when the service refuses a replay', async () => {
    const { api } = fakeApi((_path, options) => options?.method === 'POST'
      ? new ApiError({ status: 409, title: 'Conflict', code: 'LEDGER.MESSAGE_NOT_REPLAYABLE', detail: 'Message 7 is out of date' })
      : undefined)
    const wrapper = await openMessages(api)
    await wrapper.get('[data-test="replay"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-test="action-problem"]').text()).toContain('out of date')
  })
})

describe('sample data of the static demo', () => {
  const now = Date.parse('2027-02-10T12:00:00Z')
  const sample = createStaticAdmin(() => now)
  const api = createApiClient({
    token: () => null,
    onUnauthorized: () => {},
    fetch: async (input, init) => sample.respond(init?.method ?? 'GET', new URL(String(input), 'http://static.invalid'),
      'OPERATOR', typeof init?.body === 'string' ? init.body : null),
  })

  it('is always recent and adds up between the two reports', async () => {
    const [from, to] = lastDays(7, now)
    const [usage, cache] = await Promise.all([admin.usage(api, from, to), admin.cache(api, from, to)])
    const sum = (values: number[]) => values.reduce((a, b) => a + b, 0)
    expect(new Set(usage.items.map((i) => i.date)).size).toBe(7)
    expect(sum(usage.items.map((i) => i.requests))).toBe(sumCache(cache.items).requests)
    expect(sum(usage.items.map((i) => i.cacheHits))).toBe(sumCache(cache.items).hits)
    expect(sum(usage.items.map((i) => Number(i.cost)))).toBeCloseTo(Number(usage.totals[0]!.cost), 6)
    expect(cache.items.every((i) => i.requests === i.hits + i.misses + i.skipped + i.bypassed)).toBe(true)
  })

  it('replays and discards like the services do', async () => {
    const [mismatch, conflict, dead] = await admin.messages(api, 'ledger')
    await expect(admin.replay(api, conflict!)).rejects.toMatchObject({ problem: { status: 409 } })
    expect((await admin.replay(api, dead!)).message.status).toBe('SUCCEEDED')
    const discarded = await admin.discard(api, conflict!, '重复录入')
    expect(discarded.actions).toMatchObject([{ action: 'DISCARD', reason: '重复录入', fromStatus: 'FAILED' }])
    expect((await admin.messages(api, 'ledger')).map((m) => m.id)).toEqual([mismatch!.id])
    const [outbox] = await admin.messages(api, 'scf-core')
    expect((await admin.replay(api, outbox!)).message.status).toBe('PENDING')
    expect(await admin.messages(api, 'scf-core')).toEqual([])
  })
})
