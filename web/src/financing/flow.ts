import type { Persona } from '../api/client'
import type { ConfirmationView, FinancingView, OrderView, ReceivableView } from '../api/scf'

/**
 * The P1 receivable story as a sequence of steps (docs/demo/p1.md, stage B). The page keeps only the
 * records scf-core returned; which step comes next is derived from their states, like a state machine
 * read from the data instead of stored beside it.
 */
export type StepId = 'place' | 'ship' | 'receive' | 'confirm' | 'apply' | 'approve' | 'prepare' | 'operator'
  | 'settle' | 'done'

export interface StepInfo {
  id: StepId
  title: string
  /** Who acts; null for the operator step, which no browser persona may perform. */
  persona: Persona | null
  description: string
}

export const STEPS: readonly StepInfo[] = [
  { id: 'place', title: '下单', persona: 'BUYER', description: '买方下单，订单带上 IoT 批次号' },
  { id: 'ship', title: '发货', persona: 'SUPPLIER', description: '供应商发出这批冷链水果' },
  { id: 'receive', title: '收货', persona: 'BUYER', description: '买方收货，生成供应商的应收账款' },
  { id: 'confirm', title: '确权', persona: 'BUYER', description: '买方作为债务人确认这笔应收' },
  { id: 'apply', title: '申请融资', persona: 'SUPPLIER', description: '供应商拿应收向资金方申请融资' },
  { id: 'approve', title: '审批', persona: 'FUNDER', description: '资金方审批融资申请' },
  { id: 'prepare', title: '确认放款', persona: 'FUNDER', description: '资金方发起放款，生成待复核的放款确认单' },
  { id: 'operator', title: '运维复核', persona: null, description: '运维用操作员令牌在内网确认后才真正放款' },
  { id: 'settle', title: '结清', persona: 'FUNDER', description: '到期买方付款，融资结清，应收关闭' },
] as const

export interface FlowState {
  order?: OrderView
  receivable?: ReceivableView
  financing?: FinancingView
  confirmation?: ConfirmationView
  /**
   * Requests whose outcome is unknown (network error, 5xx), by step: a retry resends exactly this key and
   * body, because scf-core answers a reused key with different parameters with 409 REQUEST_ID_CONFLICT.
   */
  pending: Partial<Record<StepId, PendingRequest>>
  /** The key the order was placed with, kept to show that resending it creates no second order. */
  placeKey?: string
}

export interface PendingRequest {
  key: string
  /** The command's parameters as first sent (order form, financing amount, ...); absent for bodiless commands. */
  body?: unknown
}

export function emptyFlow(): FlowState {
  return { pending: {} }
}

/** The payout confirmation can be prepared again once the current one has expired (FinancingService). */
export function confirmationExpired(state: FlowState, now: number = Date.now()): boolean {
  const expiresAt = state.confirmation ? Date.parse(state.confirmation.expiresAt) : Number.NaN
  return !Number.isNaN(expiresAt) && now >= expiresAt
}

export function currentStep(state: FlowState): StepId {
  const { order, receivable, financing } = state
  if (!order || order.status === 'CANCELLED') return 'place'
  if (order.status === 'PLACED') return 'ship'
  if (!receivable) return 'receive'
  switch (receivable.status) {
    case 'CREATED':
      return 'confirm'
    case 'CONFIRMED':
      return 'apply'
    case 'CANCELLED':
      return 'place'
    case 'SETTLED':
      return 'done'
    default:
      break
  }
  switch (financing?.status) {
    case undefined:
    case 'REJECTED':
      return 'apply'
    case 'REQUESTED':
      return 'approve'
    case 'APPROVED':
      return 'prepare'
    case 'PENDING_CONFIRMATION':
      return 'operator'
    case 'DISBURSED':
      return 'settle'
    case 'SETTLED':
      return 'done'
  }
}

export function stepIndex(step: StepId): number {
  return step === 'done' ? STEPS.length : STEPS.findIndex((s) => s.id === step)
}

/** The persona a session with these roles acts as, if it is one of the demo personas. */
export function personaOf(roles: readonly string[]): Persona | null {
  for (const persona of ['BUYER', 'SUPPLIER', 'FUNDER', 'OPERATOR'] as const) {
    if (roles.includes(persona)) return persona
  }
  return null
}

export const PERSONA_LABEL: Record<Persona, string> = { BUYER: '买方', SUPPLIER: '供应商', FUNDER: '资金方', OPERATOR: '运维' }

/**
 * Whether a failed command may have taken effect. Only then is the idempotency key kept for the retry;
 * a 4xx is a definite "no" (bad request, forbidden, wrong state), so the next attempt is a new request.
 */
export function outcomeUnknown(status: number): boolean {
  return status === 0 || status >= 500
}

/** sessionStorage, like the session itself: the demo state dies with the tab. Holds no token. */
export const FLOW_STORAGE_KEY = 'trustscf.financing-flow'

export function loadFlow(storage: Storage = sessionStorage): FlowState {
  const raw = storage.getItem(FLOW_STORAGE_KEY)
  if (!raw) return emptyFlow()
  try {
    const value = JSON.parse(raw) as FlowState
    if (value && typeof value === 'object' && value.pending && typeof value.pending === 'object') {
      return value
    }
  } catch {
    // Corrupt entry: start over.
  }
  storage.removeItem(FLOW_STORAGE_KEY)
  return emptyFlow()
}

export function saveFlow(state: FlowState, storage: Storage = sessionStorage): void {
  storage.setItem(FLOW_STORAGE_KEY, JSON.stringify(state))
}

/** Ledger business keys of this story (scf-core's outbox, ADR-0006). */
export function chainKeys(state: FlowState): { label: string, key: string }[] {
  const keys: { label: string, key: string }[] = []
  if (state.order?.batchNo) keys.push({ label: '订单存证', key: `recon:${state.order.batchNo}:ORDER:${state.order.orderNo}` })
  if (state.receivable) keys.push({ label: '应收状态', key: state.receivable.receivableNo })
  if (state.financing) {
    keys.push({ label: '放款存证', key: `${state.financing.financingNo}:DISBURSED` })
    keys.push({ label: '结清存证', key: `${state.financing.financingNo}:SETTLED` })
  }
  return keys
}
