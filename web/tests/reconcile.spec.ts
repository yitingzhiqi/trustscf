import { describe, expect, it, vi } from 'vitest'
import type { ApiClient } from '../src/api/client'
import { ApiError } from '../src/api/problem'
import {
  buildMatrix, flaggedDocuments, missingCells, reconcile, signedAmount, type ReconDocument, type ReconRun,
} from '../src/api/reconcile'

let nextId = 1
function doc(partial: Partial<ReconDocument> & Pick<ReconDocument, 'docType' | 'docNo'>): ReconDocument {
  return {
    id: nextId++, batchNo: 'B-1', sourceParty: 'BUYER', orderNo: null, invoiceNo: null, quantity: null, amount: null,
    currency: 'CNY', issuedOn: '2026-12-20', businessKey: `recon:B-1:${partial.docType}:${partial.docNo}`,
    contentHash: 'h', ...partial,
  }
}

function run(discrepancies: ReconRun['discrepancies']): ReconRun {
  return {
    runId: 1, batchNo: 'B-1', inputFingerprint: 'f', documentCount: 0, discrepancyCount: discrepancies.length,
    createdAt: '2026-12-20T08:00:00Z', replayed: false, discrepancies,
  }
}

const ref = (d: ReconDocument) => ({ id: d.id, docType: d.docType, docNo: d.docNo, sourceParty: d.sourceParty, contentHash: d.contentHash })

describe('buildMatrix', () => {
  it('hangs receipts and invoices off orders, payments off invoices, and keeps orphans in a last row', () => {
    const order = doc({ docType: 'ORDER', docNo: 'PO-1', quantity: 10, amount: '100.00' })
    const receipt = doc({ docType: 'RECEIPT', docNo: 'GR-1', orderNo: 'PO-1', quantity: 9 })
    const invoice = doc({ docType: 'INVOICE', docNo: 'INV-1', orderNo: 'PO-1', sourceParty: 'SELLER' })
    const payment = doc({ docType: 'PAYMENT', docNo: 'PAY-1', invoiceNo: 'INV-1' })
    const strayReceipt = doc({ docType: 'RECEIPT', docNo: 'GR-9', orderNo: 'PO-404' })
    const strayPayment = doc({ docType: 'PAYMENT', docNo: 'PAY-9', invoiceNo: 'INV-404' })
    const order2 = doc({ docType: 'ORDER', docNo: 'PO-2' })

    const rows = buildMatrix([payment, strayPayment, invoice, receipt, order, strayReceipt, order2])
    expect(rows.map((r) => r.orderNo)).toEqual(['PO-1', 'PO-2', null])
    expect(rows[0]!.cells).toEqual({ ORDER: [order], RECEIPT: [receipt], INVOICE: [invoice], PAYMENT: [payment] })
    expect(rows[1]!.cells.RECEIPT).toEqual([])
    expect(rows[2]!.cells.RECEIPT).toEqual([strayReceipt])
    expect(rows[2]!.cells.PAYMENT).toEqual([strayPayment])
  })

  it('keeps every version of a document number in its cell', () => {
    const order = doc({ docType: 'ORDER', docNo: 'PO-1' })
    const v1 = doc({ docType: 'INVOICE', docNo: 'INV-1', orderNo: 'PO-1', amount: '100.00' })
    const v2 = doc({ docType: 'INVOICE', docNo: 'INV-1', orderNo: 'PO-1', amount: '110.00' })
    const rows = buildMatrix([order, v1, v2])
    expect(rows).toHaveLength(1)
    expect(rows[0]!.cells.INVOICE).toEqual([v1, v2])
  })

  it('has no orphan row when everything links', () => {
    expect(buildMatrix([doc({ docType: 'ORDER', docNo: 'PO-1' })]).map((r) => r.orderNo)).toEqual(['PO-1'])
    expect(buildMatrix([])).toEqual([])
  })
})

describe('highlighting', () => {
  it('flags every document a finding involves, once per type', () => {
    const order = doc({ docType: 'ORDER', docNo: 'PO-1' })
    const invoice = doc({ docType: 'INVOICE', docNo: 'INV-1', orderNo: 'PO-1' })
    const findings = run([
      { id: 1, seq: 1, type: 'INVOICE_AMOUNT_MISMATCH', orderNo: 'PO-1', invoiceNo: 'INV-1', quantityDiff: null, amountDiff: '10.00', currency: 'CNY', documents: [ref(order), ref(invoice)] },
      { id: 2, seq: 2, type: 'MISSING_PAYMENT', orderNo: 'PO-1', invoiceNo: 'INV-1', quantityDiff: null, amountDiff: null, currency: null, documents: [ref(invoice)] },
    ])
    const flagged = flaggedDocuments(findings)
    expect(flagged.get(order.id)).toEqual(['INVOICE_AMOUNT_MISMATCH'])
    expect(flagged.get(invoice.id)).toEqual(['INVOICE_AMOUNT_MISMATCH', 'MISSING_PAYMENT'])
    expect(flaggedDocuments(null).size).toBe(0)
  })

  it('marks the empty cell a missing document should be in', () => {
    const order = doc({ docType: 'ORDER', docNo: 'PO-1' })
    const invoice = doc({ docType: 'INVOICE', docNo: 'INV-1', orderNo: 'PO-1' })
    const rows = buildMatrix([order, invoice])
    const findings = run([
      { id: 1, seq: 1, type: 'MISSING_RECEIPT', orderNo: 'PO-1', invoiceNo: null, quantityDiff: null, amountDiff: null, currency: null, documents: [ref(order)] },
      { id: 2, seq: 2, type: 'MISSING_PAYMENT', orderNo: null, invoiceNo: 'INV-1', quantityDiff: null, amountDiff: null, currency: null, documents: [ref(invoice)] },
    ])
    expect([...missingCells(findings, rows)].sort()).toEqual(['PO-1|PAYMENT', 'PO-1|RECEIPT'])
  })

  it('formats signed differences', () => {
    expect(signedAmount('1200.5', 'CNY')).toBe('+1,200.50 CNY')
    expect(signedAmount('-3', null)).toBe('−3.00')
    expect(signedAmount(null, 'CNY')).toBe('—')
  })
})

describe('reconcile calls', () => {
  function fakeApi(result: unknown) {
    const request = vi.fn(async () => {
      if (result instanceof ApiError) throw result
      return result
    })
    return { api: { request, login: vi.fn() } as unknown as ApiClient, request }
  }

  it('builds paths from validated batch numbers and refuses others', async () => {
    const { api, request } = fakeApi([])
    await reconcile.documents(api, 'BATCH-00000')
    await reconcile.run(api, 'BATCH-00000')
    await reconcile.arbitrate(api, 7)
    expect(request.mock.calls).toEqual([
      ['/api/reconcile/batches/BATCH-00000/documents'],
      ['/api/reconcile/batches/BATCH-00000/runs', { method: 'POST' }],
      ['/api/reconcile/discrepancies/7/arbitration'],
    ])
    await expect(reconcile.documents(api, '../x')).rejects.toThrow('batch number')
    expect(() => reconcile.run(api, '../x')).toThrow()
    expect(() => reconcile.arbitrate(api, 1.5)).toThrow()
  })

  it('reads a 404 as "nothing yet" but passes other failures on', async () => {
    const notFound = new ApiError({ status: 404, title: 'Not Found', code: 'RECONCILE.RUN_NOT_FOUND' })
    await expect(reconcile.latestRun(fakeApi(notFound).api, 'B-1')).resolves.toBeNull()
    await expect(reconcile.documents(fakeApi(notFound).api, 'B-1')).resolves.toEqual([])
    const down = new ApiError({ status: 503, title: 'Unavailable' })
    await expect(reconcile.latestRun(fakeApi(down).api, 'B-1')).rejects.toBe(down)
  })
})
