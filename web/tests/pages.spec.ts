import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'
import { apiKey, type ApiClient, type RequestOptions } from '../src/api/client'
import { ApiError } from '../src/api/problem'
import { emptyFlow, saveFlow } from '../src/financing/flow'
import { useSessionStore } from '../src/stores/session'
import FinancingView from '../src/views/FinancingView.vue'
import IotView from '../src/views/IotView.vue'

const tokenFor = (persona: string) => ({
  accessToken: `tok-${persona}`, tokenType: 'Bearer', expiresIn: 900, callerId: `${persona}-0001`, roles: [persona],
})

type Handler = (path: string, options?: RequestOptions) => unknown

function fakeApi(handler: Handler) {
  const request = vi.fn(async (path: string, options?: RequestOptions) => {
    const result = handler(path, options)
    if (result instanceof ApiError) throw result
    return result
  })
  const login = vi.fn(async (persona: string) => tokenFor(persona))
  return { api: { request, login } as unknown as ApiClient, request, login }
}

async function mountPage(component: object, api: ApiClient, persona = 'BUYER') {
  const pinia = createPinia()
  setActivePinia(pinia)
  useSessionStore().start(tokenFor(persona))
  const wrapper = mount(component, { global: { plugins: [pinia, ElementPlus], provide: { [apiKey as symbol]: api } } })
  await flushPromises()
  return wrapper
}

const placed = {
  id: '11', orderNo: 'PO-11', batchNo: 'BATCH-00000', buyerId: 'BUYER-0001', supplierId: 'SUPPLIER-0001',
  sku: 'FRUIT-CHERRY-5KG', quantity: 1200, unitPrice: 86.5, currency: 'CNY', paymentTermDays: 90, status: 'PLACED',
}

const ledgerEmpty: Handler = (path) => (path.startsWith('/api/ledger/history/') ? [] : undefined)

describe('FinancingView', () => {
  beforeEach(() => sessionStorage.clear())

  it('places the order as the buyer with an idempotency key and moves on to shipping', async () => {
    const { api, request } = fakeApi((path, options) => (path === '/api/scf/orders' ? placed : ledgerEmpty(path, options)))
    const wrapper = await mountPage(FinancingView, api)
    expect(wrapper.get('[data-test="step-title"]').text()).toBe('下单')
    await wrapper.get('[data-test="act"]').trigger('click')
    await flushPromises()

    const call = request.mock.calls.find(([path]) => path === '/api/scf/orders')!
    expect(call[1]).toMatchObject({ method: 'POST', body: { buyerId: 'BUYER-0001', batchNo: 'BATCH-00000', quantity: 1200 } })
    expect(call[1]?.headers?.['Idempotency-Key']).toMatch(/.+/)
    expect(wrapper.get('[data-test="step-title"]').text()).toBe('发货')
    // Shipping is the supplier's: the page offers a switch instead of acting as the buyer.
    expect(wrapper.find('[data-test="switch"]').text()).toContain('切换为供应商')
  })

  it('switches persona through the demo login', async () => {
    saveFlow({ ...emptyFlow(), order: placed as never })
    const { api, login } = fakeApi(ledgerEmpty)
    const wrapper = await mountPage(FinancingView, api)
    await wrapper.get('[data-test="switch"]').trigger('click')
    await flushPromises()
    expect(login).toHaveBeenCalledWith('SUPPLIER')
    expect(useSessionStore().callerId).toBe('SUPPLIER-0001')
    expect(wrapper.find('[data-test="act"]').text()).toBe('发货')
  })

  it('shows the 403 when the wrong party tries anyway, and the next try is a new request', async () => {
    saveFlow({ ...emptyFlow(), order: placed as never })
    const forbidden = new ApiError({ status: 403, title: 'Forbidden', code: 'COMMON.FORBIDDEN', requestId: 'r-1' })
    const { api, request } = fakeApi((path, options) => (path.endsWith('/shipment') ? forbidden : ledgerEmpty(path, options)))
    const wrapper = await mountPage(FinancingView, api)
    await wrapper.get('[data-test="try-anyway"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-test="problem"]').text()).toContain('COMMON.FORBIDDEN')
    await wrapper.get('[data-test="try-anyway"]').trigger('click')
    await flushPromises()
    const keys = request.mock.calls.filter(([path]) => path.endsWith('/shipment')).map(([, o]) => o?.headers?.['Idempotency-Key'])
    expect(keys).toHaveLength(2)
    expect(keys[0]).not.toBe(keys[1])
  })

  it('retries with the same key when the outcome is unknown', async () => {
    saveFlow({ ...emptyFlow(), order: placed as never })
    let calls = 0
    const { api, request } = fakeApi((path, options) => {
      if (path.endsWith('/shipment')) {
        calls++
        return calls === 1 ? new ApiError({ status: 0, title: 'network' }) : { ...placed, status: 'SHIPPED' }
      }
      return ledgerEmpty(path, options)
    })
    const wrapper = await mountPage(FinancingView, api, 'SUPPLIER')
    await wrapper.get('[data-test="act"]').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('重试会原样重发同一请求')
    await wrapper.get('[data-test="act"]').trigger('click')
    await flushPromises()
    const keys = request.mock.calls.filter(([path]) => path.endsWith('/shipment')).map(([, o]) => o?.headers?.['Idempotency-Key'])
    expect(keys[0]).toBe(keys[1])
    expect(wrapper.get('[data-test="step-title"]').text()).toBe('收货')
  })

  it('replays the original parameters with the pending key, whatever the form shows now', async () => {
    let calls = 0
    const { api, request } = fakeApi((path, options) => {
      if (path === '/api/scf/orders') {
        calls++
        return calls === 1 ? new ApiError({ status: 503, title: 'Service Unavailable' }) : placed
      }
      return ledgerEmpty(path, options)
    })
    const wrapper = await mountPage(FinancingView, api)
    await wrapper.get('[data-test="act"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="pending-note"]').exists()).toBe(true)
    // Reload: the pending request survives in sessionStorage, and the form cannot change what is resent.
    wrapper.unmount()
    const again = await mountPage(FinancingView, api)
    expect(again.find('form').classes().join(' ') + again.html()).toContain('is-disabled')
    await again.get('[data-test="act"]').trigger('click')
    await flushPromises()
    const sent = request.mock.calls.filter(([path]) => path === '/api/scf/orders').map(([, o]) => o)
    expect(sent).toHaveLength(2)
    expect(sent[1]?.headers).toEqual(sent[0]?.headers)
    expect(sent[1]?.body).toEqual(sent[0]?.body)
    expect(again.get('[data-test="step-title"]').text()).toBe('发货')
  })

  it('lets the funder prepare a new confirmation once the operator missed the deadline', async () => {
    saveFlow({
      ...emptyFlow(),
      order: { ...placed, status: 'RECEIVED' } as never,
      receivable: { id: '22', receivableNo: 'RCV-22', amount: 103800, status: 'FINANCING_REQUESTED' } as never,
      financing: { id: '33', financingNo: 'FIN-33', amount: 83040, status: 'PENDING_CONFIRMATION' } as never,
      confirmation: { id: '44', financingId: '33', expiresAt: '2000-01-01T00:00:00Z' },
    })
    const fresh = { id: '45', financingId: '33', expiresAt: '2999-01-01T00:00:00Z' }
    const { api, request } = fakeApi((path, options) => {
      if (path.endsWith('/disbursement-preparation')) return fresh
      if (path === '/api/scf/receivables/22/financings/33') return { id: '33', financingNo: 'FIN-33', status: 'PENDING_CONFIRMATION' }
      if (path === '/api/scf/receivables/22') return { id: '22', receivableNo: 'RCV-22', status: 'FINANCING_REQUESTED' }
      return ledgerEmpty(path, options)
    })
    const wrapper = await mountPage(FinancingView, api, 'FUNDER')
    expect(wrapper.find('[data-test="expired"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="operator-command"]').exists()).toBe(false)
    await wrapper.get('[data-test="prepare-again"]').trigger('click')
    await flushPromises()
    expect(request.mock.calls.some(([path]) => path.endsWith('/disbursement-preparation'))).toBe(true)
    expect(wrapper.find('[data-test="expired"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="operator-command"]').text()).toContain('"confirmationId":"45"')
  })

  it('leaves the payout to the operator: no button, a command without any token', async () => {
    saveFlow({
      ...emptyFlow(),
      order: { ...placed, status: 'RECEIVED' } as never,
      receivable: { id: '22', receivableNo: 'RCV-22', amount: 103800, status: 'FINANCING_REQUESTED' } as never,
      financing: { id: '33', financingNo: 'FIN-33', amount: 83040, status: 'PENDING_CONFIRMATION' } as never,
      confirmation: { id: '44', financingId: '33', expiresAt: '2999-01-01T00:00:00Z' },
    })
    // On entry the page reads the financing again; scf-core still has it waiting for the operator.
    const { api } = fakeApi((path, options) => {
      if (path === '/api/scf/receivables/22/financings/33') return { id: '33', financingNo: 'FIN-33', amount: 83040, status: 'PENDING_CONFIRMATION' }
      if (path === '/api/scf/receivables/22') return { id: '22', receivableNo: 'RCV-22', amount: 103800, status: 'FINANCING_REQUESTED' }
      return ledgerEmpty(path, options)
    })
    const wrapper = await mountPage(FinancingView, api, 'FUNDER')
    expect(wrapper.find('[data-test="act"]').exists()).toBe(false)
    const command = wrapper.get('[data-test="operator-command"]').text()
    expect(command).toContain('/api/scf/internal/receivables/22/financings/33/disbursement-confirmation')
    expect(command).toContain('"confirmationId":"44"')
    expect(command).toContain('$TRUSTSCF_SCF_FINANCING_OPERATOR_TOKEN')
    expect(command).not.toContain('tok-')
  })

  it('reads the financing again on entry, so an approval made on the risk agent page shows up', async () => {
    saveFlow({
      ...emptyFlow(),
      order: { ...placed, status: 'RECEIVED' } as never,
      receivable: { id: '22', receivableNo: 'RCV-22', amount: 103800, status: 'FINANCING_REQUESTED' } as never,
      financing: { id: '33', financingNo: 'FIN-33', amount: 83040, status: 'REQUESTED' } as never,
    })
    const { api, request } = fakeApi((path, options) => {
      if (path === '/api/scf/receivables/22/financings/33') return { id: '33', financingNo: 'FIN-33', amount: 83040, status: 'APPROVED' }
      if (path === '/api/scf/receivables/22') return { id: '22', receivableNo: 'RCV-22', amount: 103800, status: 'FINANCING_REQUESTED' }
      return ledgerEmpty(path, options)
    })
    const wrapper = await mountPage(FinancingView, api, 'FUNDER')
    expect(request).toHaveBeenCalledWith('/api/scf/receivables/22/financings/33')
    expect(wrapper.get('[data-test="step-title"]').text()).toBe('确认放款')
    expect(request.mock.calls.some(([path]) => String(path).endsWith('/approval'))).toBe(false)
  })

  it('shows that resending the order with the same key creates no second order', async () => {
    saveFlow({ ...emptyFlow(), order: placed as never, placeKey: 'k-place' })
    const { api, request } = fakeApi((path, options) => (path === '/api/scf/orders' ? placed : ledgerEmpty(path, options)))
    const wrapper = await mountPage(FinancingView, api)
    await wrapper.get('[data-test="replay"]').trigger('click')
    await flushPromises()
    expect(request.mock.calls.find(([path]) => path === '/api/scf/orders')?.[1]?.headers?.['Idempotency-Key']).toBe('k-place')
    expect(wrapper.get('[data-test="replay-note"]').text()).toContain('没有生成第二张订单')
  })
})

const windows = {
  batchId: 'BATCH-00000',
  truncated: false,
  windows: [
    { windowStart: '2026-12-09T08:00:00Z', windowEnd: '2026-12-09T08:01:00Z', anchorKey: 'IOT:dev:BATCH-00000:20261209T0800Z',
      merkleRoot: 'aa'.repeat(32), readings: 60, deviceCount: 3, temperatureMin: 3, temperatureMax: 6, temperatureAvg: 4.5,
      excursionReadings: 0, anchorStatus: 'SUCCEEDED' },
    { windowStart: '2026-12-09T08:01:00Z', windowEnd: '2026-12-09T08:02:00Z', anchorKey: 'IOT:dev:BATCH-00000:20261209T0801Z',
      merkleRoot: 'bb'.repeat(32), readings: 60, deviceCount: 3, temperatureMin: 3, temperatureMax: 9.5, temperatureAvg: 6,
      excursionReadings: 4, anchorStatus: 'SUCCEEDED' },
  ],
}

describe('IotView', () => {
  it('lists the windows with their totals and chart, and verifies each original', async () => {
    const { api } = fakeApi((path) => {
      if (path === '/api/iot/batches/BATCH-00000/windows') return windows
      if (path.endsWith('/20261209T0800Z/verification')) {
        return { status: 'MATCH', anchorKey: windows.windows[0]!.anchorKey, recomputedRoot: 'aa', onChainRoot: 'aa', readings: 60, problems: [] }
      }
      if (path.endsWith('/20261209T0801Z/verification')) {
        return { status: 'MISMATCH', anchorKey: windows.windows[1]!.anchorKey, recomputedRoot: 'cc', onChainRoot: 'bb', readings: 60, problems: [] }
      }
      return []
    })
    const wrapper = await mountPage(IotView, api)
    expect(wrapper.find('[data-test="temperature-chart"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="excursions"]').text()).toContain('4')
    const buttons = wrapper.findAll('[data-test="verify"]')
    expect(buttons).toHaveLength(2)
    await buttons[0]!.trigger('click')
    await buttons[1]!.trigger('click')
    await flushPromises()
    const results = wrapper.findAll('[data-test="verify-result"]').map((r) => r.text())
    expect(results).toEqual(['原文与链上一致', '原文被改过：重算的根与链上不一致'])
  })

  it('shows the platform error when the batch cannot be read', async () => {
    const { api } = fakeApi(() => new ApiError({ status: 503, title: 'Service Unavailable', code: 'IOT.QUERY_UNAVAILABLE' }))
    const wrapper = await mountPage(IotView, api)
    expect(wrapper.get('[data-test="problem"]').text()).toContain('IOT.QUERY_UNAVAILABLE')
  })
})
