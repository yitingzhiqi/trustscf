import type { ApiClient } from './client'
import { ApiError } from './problem'
import type { VerifyStatus } from './ledger'

/**
 * reconcile's public API through gateway-edge (T107, ADR-0013). Amounts arrive as strings with two decimals,
 * ids of stored rows as numbers (they stay far below 2^53).
 */
export type DocType = 'ORDER' | 'RECEIPT' | 'INVOICE' | 'PAYMENT'
export type SourceParty = 'BUYER' | 'SELLER' | 'LOGISTICS' | 'FINANCIER'

export type DiscrepancyType =
  | 'MISSING_RECEIPT' | 'MISSING_INVOICE' | 'MISSING_PAYMENT'
  | 'RECEIPT_QUANTITY_MISMATCH' | 'INVOICE_QUANTITY_MISMATCH' | 'INVOICE_AMOUNT_MISMATCH' | 'PAYMENT_AMOUNT_MISMATCH'
  | 'DUPLICATE_INVOICE' | 'DUPLICATE_PAYMENT' | 'CURRENCY_MISMATCH' | 'CONFLICTING_VERSIONS' | 'ORPHAN_DOCUMENT'

export interface ReconDocument {
  id: number
  batchNo: string
  docType: DocType
  docNo: string
  sourceParty: SourceParty
  orderNo: string | null
  invoiceNo: string | null
  quantity: number | null
  amount: string | null
  currency: string | null
  issuedOn: string | null
  businessKey: string
  contentHash: string
}

export interface DocumentRef {
  id: number
  docType: DocType
  docNo: string
  sourceParty: SourceParty
  contentHash: string
}

export interface Discrepancy {
  id: number
  seq: number
  type: DiscrepancyType
  orderNo: string | null
  invoiceNo: string | null
  quantityDiff: number | null
  amountDiff: string | null
  currency: string | null
  documents: DocumentRef[]
}

export interface ReconRun {
  runId: number
  batchNo: string
  inputFingerprint: string
  documentCount: number
  discrepancyCount: number
  createdAt: string
  replayed: boolean | null
  discrepancies: Discrepancy[]
}

export type Verdict = 'TAMPERED' | 'AUTHENTIC' | 'UNDECIDABLE'

export interface Arbitration {
  verdict: Verdict
  documents: {
    document: DocumentRef
    businessKey: string
    recomputedHash: string
    status: VerifyStatus
    onChainHash: string | null
  }[]
}

/** reconcile's identifier rule (ReconcileController.ID), checked here so a typo never becomes a request. */
export const RECON_ID = /^[A-Za-z0-9][A-Za-z0-9._-]{0,39}$/

function batch(batchNo: string): string {
  if (!RECON_ID.test(batchNo)) throw new Error(`not a batch number: ${batchNo}`)
  return `/api/reconcile/batches/${batchNo}`
}

/** A 404 for "nothing here yet" is an answer, not a failure. */
async function orNull<T>(call: Promise<T>): Promise<T | null> {
  try {
    return await call
  } catch (e) {
    if (e instanceof ApiError && e.problem.status === 404) return null
    throw e
  }
}

export const reconcile = {
  /** Every stored version of every document of the batch; empty when the batch has none. */
  documents: async (api: ApiClient, batchNo: string) =>
    (await orNull(api.request<ReconDocument[]>(`${batch(batchNo)}/documents`))) ?? [],
  /** The latest run, or null when the batch was never reconciled. */
  latestRun: (api: ApiClient, batchNo: string) => orNull(api.request<ReconRun>(`${batch(batchNo)}/runs/latest`)),
  /**
   * Reconciles the batch. Safe to repeat: the run is keyed by the batch and a fingerprint of its input
   * (ADR-0013), so the same documents give back the stored run with replayed=true.
   */
  run: (api: ApiClient, batchNo: string) => api.request<ReconRun>(`${batch(batchNo)}/runs`, { method: 'POST' }),
  /** Checks every document of one finding against the chain. Read-only. */
  arbitrate: (api: ApiClient, discrepancyId: number) => {
    if (!Number.isSafeInteger(discrepancyId) || discrepancyId < 0) throw new Error(`not a discrepancy id: ${discrepancyId}`)
    return api.request<Arbitration>(`/api/reconcile/discrepancies/${discrepancyId}/arbitration`)
  },
}

export const DOC_TYPES: readonly DocType[] = ['ORDER', 'RECEIPT', 'INVOICE', 'PAYMENT']

export const DOC_TYPE_TEXT: Record<DocType, string> = { ORDER: '订单', RECEIPT: '收货单', INVOICE: '发票', PAYMENT: '付款' }

export const PARTY_TEXT: Record<SourceParty, string> = { BUYER: '买方', SELLER: '卖方', LOGISTICS: '物流', FINANCIER: '资金方' }

export const DISCREPANCY_TEXT: Record<DiscrepancyType, string> = {
  MISSING_RECEIPT: '订单没有收货单',
  MISSING_INVOICE: '订单没有发票',
  MISSING_PAYMENT: '发票没有付款',
  RECEIPT_QUANTITY_MISMATCH: '收货数量与订单不符',
  INVOICE_QUANTITY_MISMATCH: '发票数量与订单不符',
  INVOICE_AMOUNT_MISMATCH: '发票金额与订单不符',
  PAYMENT_AMOUNT_MISMATCH: '付款金额与发票不符',
  DUPLICATE_INVOICE: '一张订单开了多张发票',
  DUPLICATE_PAYMENT: '一张发票重复付款且超付',
  CURRENCY_MISMATCH: '关联单据币种不同',
  CONFLICTING_VERSIONS: '同一单号出现不同内容',
  ORPHAN_DOCUMENT: '找不到所属订单或发票',
}

export const VERDICT_TEXT: Record<Verdict, string> = {
  TAMPERED: '有单据在上链后被改过',
  AUTHENTIC: '单据都与链上一致：是真实的业务差异',
  UNDECIDABLE: '有单据没有上链，无法裁定',
}

/** One order and everything that hangs off it, one cell per document type. */
export interface MatrixRow {
  /** The order number, or null for the row of documents that point at nothing known. */
  orderNo: string | null
  cells: Record<DocType, ReconDocument[]>
}

function emptyCells(): Record<DocType, ReconDocument[]> {
  return { ORDER: [], RECEIPT: [], INVOICE: [], PAYMENT: [] }
}

/**
 * Lays the batch out the way the reconciler links it (docs/reconcile/matching-rules.md): receipts and invoices
 * hang off an order by order number, payments off an invoice by invoice number. Documents that link to nothing
 * known go to a last row with orderNo null, so nothing is hidden. Rows follow the order numbers' first appearance.
 */
export function buildMatrix(documents: readonly ReconDocument[]): MatrixRow[] {
  const rows = new Map<string, MatrixRow>()
  const orphans: MatrixRow = { orderNo: null, cells: emptyCells() }
  const row = (orderNo: string) => {
    let r = rows.get(orderNo)
    if (!r) {
      r = { orderNo, cells: emptyCells() }
      rows.set(orderNo, r)
    }
    return r
  }
  for (const d of documents) if (d.docType === 'ORDER') row(d.docNo).cells.ORDER.push(d)

  const invoiceOrder = new Map<string, string>()
  for (const d of documents) {
    if (d.docType !== 'RECEIPT' && d.docType !== 'INVOICE') continue
    const target = d.orderNo !== null && rows.has(d.orderNo) ? rows.get(d.orderNo)! : orphans
    target.cells[d.docType].push(d)
    if (d.docType === 'INVOICE' && target !== orphans) invoiceOrder.set(d.docNo, d.orderNo!)
  }
  for (const d of documents) {
    if (d.docType !== 'PAYMENT') continue
    const orderNo = d.invoiceNo === null ? undefined : invoiceOrder.get(d.invoiceNo)
    ;(orderNo === undefined ? orphans : rows.get(orderNo)!).cells.PAYMENT.push(d)
  }
  const result = [...rows.values()]
  if (DOC_TYPES.some((t) => orphans.cells[t].length > 0)) result.push(orphans)
  return result
}

/** Which document ids each finding involves, to highlight them in the matrix. */
export function flaggedDocuments(run: ReconRun | null): Map<number, DiscrepancyType[]> {
  const flagged = new Map<number, DiscrepancyType[]>()
  for (const d of run?.discrepancies ?? []) {
    for (const ref of d.documents) {
      const types = flagged.get(ref.id) ?? []
      if (!types.includes(d.type)) types.push(d.type)
      flagged.set(ref.id, types)
    }
  }
  return flagged
}

/**
 * Findings that miss a document point at an empty cell, not at a document: MISSING_RECEIPT is about the
 * receipt column of its order. Returns "orderNo|docType" keys of those cells.
 */
export function missingCells(run: ReconRun | null, rows: readonly MatrixRow[]): Set<string> {
  const missing = new Set<string>()
  const orderOfInvoice = new Map<string, string>()
  for (const r of rows) for (const inv of r.cells.INVOICE) if (r.orderNo) orderOfInvoice.set(inv.docNo, r.orderNo)
  for (const d of run?.discrepancies ?? []) {
    if (d.type === 'MISSING_RECEIPT' && d.orderNo) missing.add(`${d.orderNo}|RECEIPT`)
    if (d.type === 'MISSING_INVOICE' && d.orderNo) missing.add(`${d.orderNo}|INVOICE`)
    if (d.type === 'MISSING_PAYMENT') {
      const orderNo = d.orderNo ?? (d.invoiceNo ? orderOfInvoice.get(d.invoiceNo) : undefined)
      if (orderNo) missing.add(`${orderNo}|PAYMENT`)
    }
  }
  return missing
}

/** "+1,200.00 CNY" style: signed, grouped, two decimals. */
export function signedAmount(amount: string | null, currency: string | null): string {
  if (amount === null) return '—'
  const value = Number(amount)
  const text = Math.abs(value).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
  return `${value > 0 ? '+' : value < 0 ? '−' : ''}${text}${currency ? ` ${currency}` : ''}`
}
