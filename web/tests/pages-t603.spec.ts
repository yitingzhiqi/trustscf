import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'
import { apiKey, type ApiClient, type RequestOptions, type StreamOptions } from '../src/api/client'
import type { Answer } from '../src/api/knowledge'
import { ApiError } from '../src/api/problem'
import type { ReconDocument, ReconRun } from '../src/api/reconcile'
import { useSessionStore } from '../src/stores/session'
import KnowledgeView from '../src/views/KnowledgeView.vue'
import ReconcileView from '../src/views/ReconcileView.vue'

type Handler = (path: string, options?: RequestOptions) => unknown

function fakeApi(handler: Handler) {
  const request = vi.fn(async (path: string, options?: RequestOptions) => {
    const result = path.startsWith('/api/ledger/history/') ? [] : handler(path, options)
    if (result instanceof ApiError) throw result
    return result
  })
  /** The handler's answer as knowledge streams it: some text, then the whole result. */
  const stream = vi.fn(async (path: string, { body, onEvent }: StreamOptions) => {
    const result = await handler(path, { body })
    if (result instanceof ApiError) throw result
    onEvent({ name: 'delta', data: '{"text":"草稿"}' })
    onEvent({ name: 'result', data: JSON.stringify(result) })
  })
  return { api: { request, stream, login: vi.fn() } as unknown as ApiClient, request, stream }
}

async function mountPage(component: object, api: ApiClient) {
  const pinia = createPinia()
  setActivePinia(pinia)
  useSessionStore().start({ accessToken: 'tok', tokenType: 'Bearer', expiresIn: 900, callerId: 'FUNDER-0001', roles: ['FUNDER'] })
  const wrapper = mount(component, {
    global: { plugins: [pinia, ElementPlus], provide: { [apiKey as symbol]: api } },
    attachTo: document.body,
  })
  await flushPromises()
  return wrapper
}

const base = { batchNo: 'BATCH-00000', currency: 'CNY', issuedOn: '2026-12-20', contentHash: 'abc', invoiceNo: null, orderNo: null }
const order: ReconDocument = { ...base, id: 1, docType: 'ORDER', docNo: 'PO-1', sourceParty: 'BUYER', quantity: 1200, amount: '103800.00', businessKey: 'recon:BATCH-00000:ORDER:PO-1' }
const receipt: ReconDocument = { ...base, id: 2, docType: 'RECEIPT', docNo: 'GR-1', sourceParty: 'BUYER', orderNo: 'PO-1', quantity: 1200, amount: null, businessKey: 'recon:BATCH-00000:RECEIPT:GR-1' }
const invoiceV1: ReconDocument = { ...base, id: 3, docType: 'INVOICE', docNo: 'INV-1', sourceParty: 'SELLER', orderNo: 'PO-1', quantity: 1200, amount: '103800.00', businessKey: 'recon:BATCH-00000:INVOICE:INV-1' }
const invoiceV2: ReconDocument = { ...invoiceV1, id: 5, amount: '114180.00', contentHash: 'def' }
const payment: ReconDocument = { ...base, id: 4, docType: 'PAYMENT', docNo: 'PAY-1', sourceParty: 'BUYER', invoiceNo: 'INV-1', quantity: null, amount: '103800.00', businessKey: 'recon:BATCH-00000:PAYMENT:PAY-1' }
const ref = (d: ReconDocument) => ({ id: d.id, docType: d.docType, docNo: d.docNo, sourceParty: d.sourceParty, contentHash: d.contentHash })

const conflictRun: ReconRun = {
  runId: 9, batchNo: 'BATCH-00000', inputFingerprint: 'f', documentCount: 5, discrepancyCount: 1,
  createdAt: '2026-12-20T08:00:00Z', replayed: null,
  discrepancies: [{ id: 31, seq: 1, type: 'CONFLICTING_VERSIONS', orderNo: 'PO-1', invoiceNo: 'INV-1', quantityDiff: null, amountDiff: null, currency: null, documents: [ref(invoiceV1), ref(invoiceV2)] }],
}

describe('ReconcileView', () => {
  beforeEach(() => sessionStorage.clear())

  it('lays the four documents side by side and highlights the ones in a finding', async () => {
    const { api } = fakeApi((path) => {
      if (path.endsWith('/documents')) return [order, receipt, invoiceV1, payment, invoiceV2]
      if (path.endsWith('/runs/latest')) return conflictRun
      return undefined
    })
    const wrapper = await mountPage(ReconcileView, api)
    expect(wrapper.get('[data-test="cell-PO-1-INVOICE"]').classes()).toContain('flagged')
    expect(wrapper.get('[data-test="cell-PO-1-INVOICE"]').text()).toContain('114,180.00')
    expect(wrapper.get('[data-test="cell-PO-1-RECEIPT"]').classes()).not.toContain('flagged')
    expect(wrapper.get('[data-test="discrepancies"]').text()).toContain('同一单号出现不同内容')
    expect(wrapper.find('[data-test="stale"]').exists()).toBe(false)
  })

  it('asks the chain which version is genuine', async () => {
    const { api, request } = fakeApi((path) => {
      if (path.endsWith('/documents')) return [order, receipt, invoiceV1, payment, invoiceV2]
      if (path.endsWith('/runs/latest')) return conflictRun
      if (path === '/api/reconcile/discrepancies/31/arbitration') {
        return {
          verdict: 'TAMPERED',
          documents: [
            { document: ref(invoiceV1), businessKey: invoiceV1.businessKey, recomputedHash: 'abc', status: 'MATCH', onChainHash: 'abc' },
            { document: ref(invoiceV2), businessKey: invoiceV2.businessKey, recomputedHash: 'def', status: 'MISMATCH', onChainHash: 'abc' },
          ],
        }
      }
      return undefined
    })
    const wrapper = await mountPage(ReconcileView, api)
    await wrapper.get('[data-test="arbitrate"]').trigger('click')
    await flushPromises()
    expect(request).toHaveBeenCalledWith('/api/reconcile/discrepancies/31/arbitration')
    const verdict = wrapper.get('[data-test="verdict"]').text()
    expect(verdict).toContain('有单据在上链后被改过')
    expect(wrapper.findAll('[data-test="checked"]').map((c) => c.text())).toEqual([
      expect.stringContaining('MATCH'), expect.stringContaining('MISMATCH'),
    ])
  })

  it('outlines the cell of a missing document and runs reconciliation on request', async () => {
    const missing: ReconRun = {
      ...conflictRun, documentCount: 2, discrepancies: [
        { id: 40, seq: 1, type: 'MISSING_INVOICE', orderNo: 'PO-1', invoiceNo: null, quantityDiff: null, amountDiff: null, currency: null, documents: [ref(order)] },
      ],
    }
    const { api, request } = fakeApi((path, options) => {
      if (path.endsWith('/documents')) return [order, receipt, invoiceV1]
      if (path.endsWith('/runs/latest')) return missing
      if (path.endsWith('/runs') && options?.method === 'POST') return { ...conflictRun, runId: 10, documentCount: 3, discrepancyCount: 0, discrepancies: [], replayed: false }
      return undefined
    })
    const wrapper = await mountPage(ReconcileView, api)
    expect(wrapper.find('[data-test="stale"]').exists()).toBe(true)
    await wrapper.get('[data-test="run"]').trigger('click')
    await flushPromises()
    expect(request).toHaveBeenCalledWith('/api/reconcile/batches/BATCH-00000/runs', { method: 'POST' })
    expect(wrapper.get('[data-test="no-discrepancy"]').text()).toContain('全部对上')
    expect(wrapper.find('[data-test="stale"]').exists()).toBe(false)
  })

  it('reloads the documents with a rerun, so documents that arrived since loading are shown and highlighted', async () => {
    let documents = [order, receipt, invoiceV1, payment]
    const { api } = fakeApi((path, options) => {
      if (path.endsWith('/documents')) return documents
      if (path.endsWith('/runs/latest')) return { ...conflictRun, documentCount: 4, discrepancyCount: 0, discrepancies: [] }
      if (path.endsWith('/runs') && options?.method === 'POST') return conflictRun
      return undefined
    })
    const wrapper = await mountPage(ReconcileView, api)
    expect(wrapper.get('[data-test="cell-PO-1-INVOICE"]').classes()).not.toContain('flagged')
    documents = [order, receipt, invoiceV1, payment, invoiceV2]
    await wrapper.get('[data-test="run"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-test="cell-PO-1-INVOICE"]').text()).toContain('114,180.00')
    expect(wrapper.get('[data-test="cell-PO-1-INVOICE"]').classes()).toContain('flagged')
    expect(wrapper.find('[data-test="stale"]').exists()).toBe(false)
  })

  it('drops a rerun that finishes after another batch was queried', async () => {
    let finishRun!: (v: unknown) => void
    const otherOrder: ReconDocument = { ...order, id: 9, batchNo: 'BATCH-00009', docNo: 'PO-9', businessKey: 'recon:BATCH-00009:ORDER:PO-9' }
    const { api } = fakeApi((path, options) => {
      if (path === '/api/reconcile/batches/BATCH-00000/runs' && options?.method === 'POST') {
        return new Promise((resolve) => { finishRun = resolve })
      }
      if (path.startsWith('/api/reconcile/batches/BATCH-00000/documents')) return [order, receipt, invoiceV1, payment, invoiceV2]
      if (path.startsWith('/api/reconcile/batches/BATCH-00000/runs/latest')) return conflictRun
      if (path.startsWith('/api/reconcile/batches/BATCH-00009/documents')) return [otherOrder]
      if (path.startsWith('/api/reconcile/batches/BATCH-00009/runs/latest')) return { ...conflictRun, batchNo: 'BATCH-00009', documentCount: 1, discrepancyCount: 0, discrepancies: [] }
      return undefined
    })
    const wrapper = await mountPage(ReconcileView, api)
    await wrapper.get('[data-test="run"]').trigger('click')
    await wrapper.get('[data-test="batch-no"]').setValue('BATCH-00009')
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    finishRun(conflictRun)
    await flushPromises()
    expect(wrapper.find('[data-test="cell-PO-9-ORDER"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="cell-PO-1-INVOICE"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="no-discrepancy"]').text()).toContain('全部对上')
  })

  it('offers no rerun while another batch is being queried', async () => {
    let finishQuery!: (v: unknown) => void
    const { api, request } = fakeApi((path) => {
      if (path.startsWith('/api/reconcile/batches/BATCH-00009/documents')) return new Promise((resolve) => { finishQuery = resolve })
      if (path.startsWith('/api/reconcile/batches/BATCH-00009/runs/latest')) return null
      if (path.endsWith('/documents')) return [order, receipt, invoiceV1, payment, invoiceV2]
      if (path.endsWith('/runs/latest')) return conflictRun
      return undefined
    })
    const wrapper = await mountPage(ReconcileView, api)
    await wrapper.get('[data-test="batch-no"]').setValue('BATCH-00009')
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(wrapper.get('[data-test="run"]').attributes('disabled')).toBeDefined()
    await wrapper.get('[data-test="run"]').trigger('click')
    await flushPromises()
    expect(request.mock.calls.some(([, o]) => o?.method === 'POST')).toBe(false)
    finishQuery([])
    await flushPromises()
    expect(wrapper.find('[data-test="empty"]').exists()).toBe(true)
  })

  it('shows an empty batch and a never-reconciled batch without errors', async () => {
    const notFound = new ApiError({ status: 404, title: 'Not Found' })
    const { api } = fakeApi(() => notFound)
    const wrapper = await mountPage(ReconcileView, api)
    expect(wrapper.find('[data-test="empty"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="problem"]').exists()).toBe(false)
  })

  it('shows the requestId when reconcile fails', async () => {
    const { api } = fakeApi(() => new ApiError({ status: 503, title: 'Service Unavailable', requestId: 'req-9' }))
    const wrapper = await mountPage(ReconcileView, api)
    expect(wrapper.get('[data-test="problem"]').text()).toContain('requestId req-9')
  })
})

const EXAMPLE_B1 = '《冷链水果采购合同（芒果，第 1 号）》现在的单价是多少？'
const ORIGINAL = '# 冷链水果采购合同\n## 第二条 标的与数量\n单价 75790 元/吨。\n## 第三条\n单次超温不超过 15 分钟。'
const start = ORIGINAL.indexOf('单价')
const answered: Answer = {
  answered: true,
  answer: '合同单价 75790 元/吨 [1]；制度规定连续超温 20 分钟告警 [2]。',
  refusalReason: null,
  citations: [
    { number: 1, chunkId: 'c1', docId: 'contract-purchase-0001', version: 2, title: '冷链水果采购合同', section: '第二条 标的与数量', text: '单价 75790 元/吨。', startOffset: start, endOffset: start + 13, contentHash: 'h1', verification: 'VERIFIED' },
    { number: 2, chunkId: 'c2', docId: 'policy-cold-chain-0001', version: 1, title: '冷链温控规定', section: '第二章', text: '连续超温 20 分钟告警', startOffset: 0, endOffset: 10, contentHash: 'h2', verification: 'NOT_ANCHORED' },
  ],
  warnings: [],
  reranked: true,
  degraded: [],
}

describe('KnowledgeView', () => {
  beforeEach(() => sessionStorage.clear())

  it('answers with clickable citations, one column per source', async () => {
    const { api, stream } = fakeApi((path) => (path === '/api/knowledge/answer/stream' ? answered : undefined))
    const wrapper = await mountPage(KnowledgeView, api)
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(stream).toHaveBeenCalledWith('/api/knowledge/answer/stream',
      expect.objectContaining({ body: { question: EXAMPLE_B1, docType: undefined } }))
    expect(wrapper.find('[data-test="draft"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="answer"]').text()).toContain('75790')
    expect(wrapper.find('[data-test="cite-1"]').exists()).toBe(true)
    expect(wrapper.findAll('[data-test="source"]')).toHaveLength(2)
    expect(wrapper.find('[data-test="side-by-side"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('未上链')
  })

  /** A stream the test drives by hand. */
  function manualApi() {
    const calls: { options: StreamOptions, end: () => void, fail: (e: unknown) => void }[] = []
    const stream = vi.fn((_path: string, options: StreamOptions) => new Promise<void>((resolve, reject) => {
      calls.push({ options, end: resolve, fail: reject })
    }))
    const text = (i: number, piece: string) =>
      calls[i]!.options.onEvent({ name: 'delta', data: JSON.stringify({ text: piece }) })
    return { api: { request: vi.fn(), stream, login: vi.fn() } as unknown as ApiClient, calls, text }
  }

  it('shows the answer while it is written, then replaces it by the checked one', async () => {
    const { api, calls, text } = manualApi()
    const wrapper = await mountPage(KnowledgeView, api)
    await wrapper.get('form').trigger('submit')
    expect(wrapper.find('[data-test="draft"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="progress"]').text()).toContain('等模型')
    text(0, '单价 ')
    await flushPromises()
    expect(wrapper.get('[data-test="draft"]').text()).toBe('单价')
    text(0, '75790 元[1]')
    await flushPromises()
    expect(wrapper.get('[data-test="draft"]').text()).toBe('单价 75790 元[1]')
    expect(wrapper.find('[data-test="answer"]').exists()).toBe(false)

    calls[0]!.options.onEvent({ name: 'result', data: JSON.stringify(answered) })
    calls[0]!.end()
    await flushPromises()
    expect(wrapper.find('[data-test="draft"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="cite-1"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('takes the text back when the answer breaks off or ends as a refusal', async () => {
    const { api, calls, text } = manualApi()
    const wrapper = await mountPage(KnowledgeView, api)
    await wrapper.get('form').trigger('submit')
    text(0, '单价[1]')
    calls[0]!.fail(new ApiError({ status: 503, title: 'Service Unavailable', code: 'KNOWLEDGE.ANSWER_UNAVAILABLE' }))
    await flushPromises()
    expect(wrapper.get('[data-test="problem"]').text()).toContain('KNOWLEDGE.ANSWER_UNAVAILABLE')
    expect(wrapper.text()).not.toContain('单价[1]')

    await wrapper.get('form').trigger('submit')
    text(1, '单价[1]')
    const refused: Answer = { ...answered, answered: false, answer: '无法回答', refusalReason: 'MODEL_DECLINED', citations: [] }
    calls[1]!.options.onEvent({ name: 'result', data: JSON.stringify(refused) })
    calls[1]!.end()
    await flushPromises()
    expect(wrapper.get('[data-test="refusal"]').text()).toContain('无法回答')
    expect(wrapper.text()).not.toContain('单价[1]')
    wrapper.unmount()
  })

  it('ignores an earlier question and closes its connection, also when the page is left', async () => {
    const { api, calls, text } = manualApi()
    const wrapper = await mountPage(KnowledgeView, api)
    await wrapper.get('form').trigger('submit')
    await wrapper.get('form').trigger('submit')
    expect(calls[0]!.options.signal!.aborted).toBe(true)
    text(0, '旧的')
    text(1, '新的')
    calls[0]!.fail(new Error('aborted'))
    await flushPromises()
    expect(wrapper.get('[data-test="draft"]').text()).toBe('新的')
    expect(wrapper.find('[data-test="problem"]').exists()).toBe(false)
    wrapper.unmount()
    expect(calls[1]!.options.signal!.aborted).toBe(true)
  })

  it('opens the original with the cited passage marked and verifies it against the chain', async () => {
    const { api, request } = fakeApi((path) => {
      if (path === '/api/knowledge/answer/stream') return answered
      if (path.endsWith('/content')) return ORIGINAL
      if (path.endsWith('/verification')) {
        return { docId: 'contract-purchase-0001', version: 2, anchorKey: 'DOC:contract-purchase-0001:v2', status: 'MISMATCH', recordedHash: 'h1', storedHash: 'x', onChainHash: 'h1' }
      }
      return undefined
    })
    const wrapper = await mountPage(KnowledgeView, api)
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    await wrapper.get('[data-test="cite-1"]').trigger('click')
    await flushPromises()
    expect(request).toHaveBeenCalledWith('/api/knowledge/documents/contract-purchase-0001/versions/2/content', { responseType: 'text' })
    const passage = document.body.querySelector('[data-test="passage"]')
    expect(passage?.textContent).toBe('单价 75790 元/吨。')
    expect(document.body.querySelector('[data-test="passage-moved"]')).toBeNull()

    ;(document.body.querySelector('[data-test="verify-original"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(document.body.querySelector('[data-test="verification"]')?.textContent).toContain('原文被改过')
    wrapper.unmount()
  })

  it('says why it refused and lists documents left out', async () => {
    const refused: Answer = {
      answered: false, answer: '根据现有资料无法回答该问题。', refusalReason: 'EVIDENCE_REJECTED', citations: [],
      warnings: [{ type: 'DOCUMENT_TAMPERED', docId: 'contract-purchase-0001', version: 2, message: 'stored original does not match the chain' }],
      reranked: true, degraded: [{ stage: 'RERANK', reason: 'MODEL_UNAVAILABLE' }],
    }
    const { api } = fakeApi(() => refused)
    const wrapper = await mountPage(KnowledgeView, api)
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(wrapper.get('[data-test="refusal"]').text()).toContain('没通过核验')
    expect(wrapper.get('[data-test="warning"]').text()).toContain('contract-purchase-0001:v2：原文在导入后被改过')
    expect(wrapper.get('[data-test="degraded"]').text()).toContain('片段重排已降级')
    expect(wrapper.find('[data-test="answer"]').exists()).toBe(false)
  })

  it('runs the search debug only when the panel is opened', async () => {
    const { api, request } = fakeApi((path) => {
      if (path === '/api/knowledge/answer/stream') return answered
      if (path === '/api/knowledge/search') {
        return {
          hits: [{ rank: 1, chunkId: 'c1', docId: 'contract-purchase-0001', version: 2, title: '冷链水果采购合同', section: '第二条', text: '单价', rrfScore: 0.0325, rerankScore: 0.91, documentScore: 0.8, vectorRank: 1, keywordRank: 2 }],
          reranked: true, degraded: [], staleDropped: 0,
          debug: { vector: [{ rank: 1, chunkId: 'c1', score: 0.8 }], keyword: [{ rank: 1, chunkId: 'c1', score: 9 }], fused: [{ chunkId: 'c1', rrfScore: 0.03, vectorRank: 1, keywordRank: 1, stale: false }], reranked: [] },
        }
      }
      return undefined
    })
    const wrapper = await mountPage(KnowledgeView, api)
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(request.mock.calls.some(([p]) => p === '/api/knowledge/search')).toBe(false)
    await wrapper.get('[data-test="debug"] .el-collapse-item__header').trigger('click')
    await flushPromises()
    const search = request.mock.calls.find(([p]) => p === '/api/knowledge/search')!
    expect(search[1]).toMatchObject({ body: { debug: true } })
    expect(wrapper.get('[data-test="debug-summary"]').text()).toContain('向量路 1 个候选')
    expect(wrapper.get('[data-test="debug-hits"]').text()).toContain('0.910')
    wrapper.unmount()
  })

  it('never shows a late verification under another document', async () => {
    let finish!: (v: unknown) => void
    const { api } = fakeApi((path) => {
      if (path === '/api/knowledge/answer/stream') return answered
      if (path.endsWith('/content')) return ORIGINAL
      if (path === '/api/knowledge/documents/contract-purchase-0001/versions/2/verification') {
        return new Promise((resolve) => { finish = resolve })
      }
      return undefined
    })
    const wrapper = await mountPage(KnowledgeView, api)
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    await wrapper.get('[data-test="cite-1"]').trigger('click')
    await flushPromises()
    ;(document.body.querySelector('[data-test="verify-original"]') as HTMLButtonElement).click()
    await flushPromises()
    await wrapper.get('[data-test="cite-2"]').trigger('click')
    await flushPromises()
    finish({ docId: 'contract-purchase-0001', version: 2, anchorKey: 'DOC:contract-purchase-0001:v2', status: 'MATCH', recordedHash: 'h1', storedHash: 'h1', onChainHash: 'h1' })
    await flushPromises()
    expect(document.body.querySelector('[data-test="verification"]')).toBeNull()
    wrapper.unmount()
  })

  it('explains the answer shown: the debug search uses the scope the question was asked with', async () => {
    const { api, request } = fakeApi((path) => {
      if (path === '/api/knowledge/answer/stream') return answered
      if (path === '/api/knowledge/search') return { hits: [], reranked: false, degraded: [], staleDropped: 0, debug: null }
      return undefined
    })
    const wrapper = await mountPage(KnowledgeView, api)
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    await wrapper.get('[data-test="question"]').setValue('另一个问题')
    ;(wrapper.vm as unknown as { docType: string }).docType = 'CONTRACT'
    await wrapper.get('[data-test="debug"] .el-collapse-item__header').trigger('click')
    await flushPromises()
    const search = request.mock.calls.find(([p]) => p === '/api/knowledge/search')!
    expect(search[1]).toMatchObject({ body: { query: EXAMPLE_B1, docType: undefined, debug: true } })
    wrapper.unmount()
  })

  it('drops a debug search that finishes after a new question was asked', async () => {
    let finishSearch!: (v: unknown) => void
    let searches = 0
    const { api } = fakeApi((path) => {
      if (path === '/api/knowledge/answer/stream') return answered
      if (path === '/api/knowledge/search') {
        searches++
        if (searches === 1) return new Promise((resolve) => { finishSearch = resolve })
        return { hits: [], reranked: false, degraded: [], staleDropped: 0, debug: { vector: [], keyword: [], fused: [], reranked: [] } }
      }
      return undefined
    })
    const wrapper = await mountPage(KnowledgeView, api)
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    await wrapper.get('[data-test="debug"] .el-collapse-item__header').trigger('click')
    await flushPromises()
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    finishSearch({ hits: [], reranked: true, degraded: [], staleDropped: 0, debug: { vector: [{ rank: 1, chunkId: 'old', score: 1 }], keyword: [], fused: [], reranked: [] } })
    await flushPromises()
    await wrapper.get('[data-test="debug"] .el-collapse-item__header').trigger('click')
    await flushPromises()
    expect(searches).toBe(2)
    expect(wrapper.get('[data-test="debug-summary"]').text()).toContain('向量路 0 个候选')
    wrapper.unmount()
  })

  it('shows the requestId when the answer fails', async () => {
    const { api } = fakeApi(() => new ApiError({ status: 503, title: 'Service Unavailable', code: 'KNOWLEDGE.ANSWER_UNAVAILABLE', requestId: 'req-5' }))
    const wrapper = await mountPage(KnowledgeView, api)
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(wrapper.get('[data-test="problem"]').text()).toContain('requestId req-5')
  })
})
