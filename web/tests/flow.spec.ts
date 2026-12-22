import { beforeEach, describe, expect, it } from 'vitest'
import {
  chainKeys, confirmationExpired, currentStep, emptyFlow, FLOW_STORAGE_KEY, loadFlow, outcomeUnknown, personaOf, saveFlow, stepIndex,
  STEPS, type FlowState,
} from '../src/financing/flow'
import { financingAmount, newIdempotencyKey, type FinancingView, type OrderView, type ReceivableView } from '../src/api/scf'

const order = (status: OrderView['status']): OrderView => ({
  id: '11', orderNo: 'PO-11', batchNo: 'BATCH-00000', buyerId: 'BUYER-0001', supplierId: 'SUPPLIER-0001',
  sku: 'FRUIT', quantity: 1200, unitPrice: 86.5, currency: 'CNY', paymentTermDays: 90, status,
})
const receivable = (status: ReceivableView['status']): ReceivableView => ({
  id: '22', receivableNo: 'RCV-22', orderId: '11', creditorId: 'SUPPLIER-0001', debtorId: 'BUYER-0001',
  amount: 103800, currency: 'CNY', dueDate: '2027-03-20', status,
})
const financing = (status: FinancingView['status']): FinancingView => ({
  id: '33', financingNo: 'FIN-33', receivableId: '22', applicationRef: 'APP-22', amount: 83040, status,
})

function flow(partial: Partial<FlowState>): FlowState {
  return { ...emptyFlow(), ...partial }
}

describe('currentStep', () => {
  it('walks the P1 story from the records scf-core returned', () => {
    expect(currentStep(emptyFlow())).toBe('place')
    expect(currentStep(flow({ order: order('PLACED') }))).toBe('ship')
    expect(currentStep(flow({ order: order('SHIPPED') }))).toBe('receive')
    expect(currentStep(flow({ order: order('RECEIVED'), receivable: receivable('CREATED') }))).toBe('confirm')
    expect(currentStep(flow({ order: order('RECEIVED'), receivable: receivable('CONFIRMED') }))).toBe('apply')
    const requested = { order: order('RECEIVED'), receivable: receivable('FINANCING_REQUESTED') }
    expect(currentStep(flow({ ...requested, financing: financing('REQUESTED') }))).toBe('approve')
    expect(currentStep(flow({ ...requested, financing: financing('APPROVED') }))).toBe('prepare')
    expect(currentStep(flow({ ...requested, financing: financing('PENDING_CONFIRMATION') }))).toBe('operator')
    const financed = { order: order('RECEIVED'), receivable: receivable('FINANCED') }
    expect(currentStep(flow({ ...financed, financing: financing('DISBURSED') }))).toBe('settle')
    expect(currentStep(flow({ order: order('RECEIVED'), receivable: receivable('SETTLED') }))).toBe('done')
  })

  it('goes back to applying after a rejection and starts over after a cancellation', () => {
    expect(currentStep(flow({ order: order('RECEIVED'), receivable: receivable('CONFIRMED'), financing: financing('REJECTED') })))
      .toBe('apply')
    expect(currentStep(flow({ order: order('CANCELLED') }))).toBe('place')
    expect(currentStep(flow({ order: order('RECEIVED'), receivable: receivable('CANCELLED') }))).toBe('place')
  })

  it('has one index per step and done after the last', () => {
    expect(stepIndex('place')).toBe(0)
    expect(stepIndex('done')).toBe(STEPS.length)
    expect(STEPS.find((s) => s.id === 'operator')?.persona).toBeNull()
  })
})

describe('helpers', () => {
  it('keeps an idempotency key only when the outcome is unknown', () => {
    expect(outcomeUnknown(0)).toBe(true)
    expect(outcomeUnknown(503)).toBe(true)
    expect(outcomeUnknown(403)).toBe(false)
    expect(outcomeUnknown(409)).toBe(false)
  })

  it('maps roles to a demo persona', () => {
    expect(personaOf(['FUNDER'])).toBe('FUNDER')
    expect(personaOf(['OPERATOR'])).toBe('OPERATOR')
    expect(personaOf(['RISK_AGENT'])).toBeNull()
  })

  it('finances 80% rounded down to the cent', () => {
    expect(financingAmount(103800)).toBe(83040)
    expect(financingAmount(0.05)).toBe(0.04)
    expect(financingAmount(1234.57)).toBe(987.65)
  })

  it('makes idempotency keys outside secure contexts too', () => {
    const insecure = { getRandomValues: (a: Uint8Array) => a.fill(171) } as unknown as Crypto
    expect(newIdempotencyKey(insecure)).toBe(`web-${'ab'.repeat(16)}`)
    expect(newIdempotencyKey()).toMatch(/^[0-9a-f-]{36}$/)
  })

  it('lists the ledger keys of the story', () => {
    expect(chainKeys(flow({ order: order('RECEIVED'), receivable: receivable('FINANCED'), financing: financing('DISBURSED') }))
      .map((k) => k.key)).toEqual(['recon:BATCH-00000:ORDER:PO-11', 'RCV-22', 'FIN-33:DISBURSED', 'FIN-33:SETTLED'])
  })
})

describe('confirmationExpired', () => {
  it('is true from the deadline on, and false without a confirmation', () => {
    const state = flow({ confirmation: { id: '44', financingId: '33', expiresAt: '2026-12-20T09:00:00Z' } })
    expect(confirmationExpired(state, Date.parse('2026-12-20T08:59:59Z'))).toBe(false)
    expect(confirmationExpired(state, Date.parse('2026-12-20T09:00:00Z'))).toBe(true)
    expect(confirmationExpired(emptyFlow())).toBe(false)
  })
})

describe('flow storage', () => {
  beforeEach(() => sessionStorage.clear())

  it('round-trips through sessionStorage and drops a corrupt entry', () => {
    saveFlow(flow({ order: order('PLACED'), pending: { ship: { key: 'k1' } } }))
    expect(loadFlow().pending.ship?.key).toBe('k1')
    sessionStorage.setItem(FLOW_STORAGE_KEY, '{not json')
    expect(loadFlow()).toEqual(emptyFlow())
    expect(sessionStorage.getItem(FLOW_STORAGE_KEY)).toBeNull()
  })
})
