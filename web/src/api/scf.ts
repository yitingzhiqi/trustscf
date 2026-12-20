import type { ApiClient } from './client'

/**
 * scf-core's public API through gateway-edge (T105, T106). Ids are snowflake numbers sent as strings,
 * because JavaScript numbers lose precision above 2^53. Every command carries an Idempotency-Key.
 */
export type OrderStatus = 'PLACED' | 'SHIPPED' | 'RECEIVED' | 'CANCELLED'
export type ReceivableStatus = 'CREATED' | 'CONFIRMED' | 'FINANCING_REQUESTED' | 'FINANCED' | 'SETTLED' | 'CANCELLED'
export type FinancingStatus = 'REQUESTED' | 'APPROVED' | 'PENDING_CONFIRMATION' | 'DISBURSED' | 'SETTLED' | 'REJECTED'

export interface OrderView {
  id: string
  orderNo: string
  batchNo: string | null
  buyerId: string
  supplierId: string
  sku: string
  quantity: number
  unitPrice: number
  currency: string
  paymentTermDays: number
  status: OrderStatus
}

export interface ReceivableView {
  id: string
  receivableNo: string
  orderId: string
  creditorId: string
  debtorId: string
  amount: number
  currency: string
  dueDate: string
  status: ReceivableStatus
}

export interface ReceiptView {
  id: string
  orderId: string
  receivedQuantity: number
  amount: number
  receivedAt: string
  receivable: ReceivableView
}

export interface FinancingView {
  id: string
  financingNo: string
  receivableId: string
  applicationRef: string
  amount: number
  status: FinancingStatus
}

export interface ConfirmationView {
  id: string
  financingId: string
  expiresAt: string
}

export interface PlaceOrder {
  buyerId: string
  supplierId: string
  sku: string
  quantity: number
  unitPrice: number
  currency: string
  paymentTermDays: number
  batchNo: string
}

const IDEMPOTENCY_KEY = 'Idempotency-Key'

function command<T>(api: ApiClient, path: string, key: string, body: unknown = {}): Promise<T> {
  return api.request<T>(path, { method: 'POST', body, headers: { [IDEMPOTENCY_KEY]: key } })
}

function id(value: string): string {
  if (!/^[0-9]{1,19}$/.test(value)) throw new Error(`not an scf-core id: ${value}`)
  return value
}

const receivables = (receivableId: string) => `/api/scf/receivables/${id(receivableId)}`
const financing = (receivableId: string, financingId: string) =>
  `${receivables(receivableId)}/financings/${id(financingId)}`

export const scf = {
  placeOrder: (api: ApiClient, key: string, order: PlaceOrder) =>
    command<OrderView>(api, '/api/scf/orders', key, order),
  getOrder: (api: ApiClient, orderId: string) => api.request<OrderView>(`/api/scf/orders/${id(orderId)}`),
  ship: (api: ApiClient, key: string, orderId: string) =>
    command<OrderView>(api, `/api/scf/orders/${id(orderId)}/shipment`, key),
  receive: (api: ApiClient, key: string, orderId: string, receivedQuantity: number) =>
    command<ReceiptView>(api, `/api/scf/orders/${id(orderId)}/receipt`, key, { receivedQuantity }),
  getReceivable: (api: ApiClient, receivableId: string) => api.request<ReceivableView>(receivables(receivableId)),
  confirmReceivable: (api: ApiClient, key: string, receivableId: string) =>
    command<ReceivableView>(api, `${receivables(receivableId)}/confirmation`, key),
  applyForFinancing: (api: ApiClient, key: string, receivableId: string, applicationRef: string, amount: number) =>
    command<FinancingView>(api, `${receivables(receivableId)}/financings`, key, { applicationRef, amount }),
  getFinancing: (api: ApiClient, receivableId: string, financingId: string) =>
    api.request<FinancingView>(financing(receivableId, financingId)),
  approve: (api: ApiClient, key: string, receivableId: string, financingId: string) =>
    command<FinancingView>(api, `${financing(receivableId, financingId)}/approval`, key),
  prepareDisbursement: (api: ApiClient, key: string, receivableId: string, financingId: string) =>
    command<ConfirmationView>(api, `${financing(receivableId, financingId)}/disbursement-preparation`, key),
  settle: (api: ApiClient, key: string, receivableId: string, financingId: string) =>
    command<FinancingView>(api, `${financing(receivableId, financingId)}/settlement`, key),
}

/** 80% of the receivable, rounded down to the cent (the ratio the P1 demo uses). */
export function financingAmount(receivableAmount: number, ratio = 0.8): number {
  return Math.floor(Math.round(receivableAmount * 100) * ratio) / 100
}

/**
 * A fresh idempotency key. crypto.randomUUID exists only in secure contexts (https or localhost), and a
 * demo may be opened over plain http on a host address, so fall back to getRandomValues, which works everywhere.
 */
export function newIdempotencyKey(c: Crypto = globalThis.crypto): string {
  if (typeof c.randomUUID === 'function') return c.randomUUID()
  const bytes = c.getRandomValues(new Uint8Array(16))
  return `web-${Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')}`
}
