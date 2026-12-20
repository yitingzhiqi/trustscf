import type { ApiClient } from './client'

/** One event of a business key on chain (ledger's EventView). */
export interface LedgerEvent {
  kind: 'ANCHOR' | 'STATE_CHANGE'
  hash: string | null
  from: string | null
  to: string | null
  blockNumber: number
  timestamp: string
}

export type VerifyStatus = 'MATCH' | 'MISMATCH' | 'NOT_ANCHORED'

export const ledger = {
  history: (api: ApiClient, businessKey: string) =>
    api.request<LedgerEvent[]>(`/api/ledger/history/${encodeURIComponent(businessKey)}`),
}
