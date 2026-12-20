import type { ApiClient } from './client'

/** One aggregated, anchored window of a shipment batch (iot-ingest, T104 / T302). */
export interface BatchWindow {
  windowStart: string
  windowEnd: string
  anchorKey: string
  merkleRoot: string
  readings: number
  deviceCount: number
  temperatureMin: number
  temperatureMax: number
  temperatureAvg: number
  excursionReadings: number
  anchorStatus: 'SUCCEEDED' | 'PENDING' | 'DEAD' | 'CONFLICT' | 'REJECTED'
}

export interface BatchWindows {
  batchId: string
  windows: BatchWindow[]
  truncated: boolean
}

/** Cold chain band for fruit; readings outside it count as excursions (flink-jobs BatchAssembler). */
export const COLD_CHAIN_MIN_C = 2
export const COLD_CHAIN_MAX_C = 8

/** Same alphabet as iot-ingest's IotTopics.isValidId, checked here so a typo never becomes a request. */
export const BATCH_ID = /^[A-Za-z0-9_-]{1,64}$/

export const iot = {
  windows: (api: ApiClient, batchId: string) => {
    if (!BATCH_ID.test(batchId)) throw new Error(`not a batch id: ${batchId}`)
    return api.request<BatchWindows>(`/api/iot/batches/${batchId}/windows`)
  },
}

/** iot-ingest's answer to "do the stored originals of this window still give the root on chain?" (T602). */
export interface WindowVerification {
  status: 'MATCH' | 'MISMATCH' | 'NOT_ANCHORED' | 'OBJECT_MISSING'
  anchorKey: string
  recomputedRoot: string | null
  onChainRoot: string | null
  readings: number
  problems: string[]
}

/** The window's label as used in ledger and object keys, e.g. 20261209T1947Z from IOT:dev:BATCH-00000:20261209T1947Z. */
export function windowLabel(window: BatchWindow): string {
  return window.anchorKey.slice(window.anchorKey.lastIndexOf(':') + 1)
}

export function verifyWindow(api: ApiClient, batchId: string, window: BatchWindow): Promise<WindowVerification> {
  const label = windowLabel(window)
  if (!BATCH_ID.test(batchId) || !/^[0-9]{8}T[0-9]{4}Z$/.test(label)) {
    throw new Error(`not a batch window: ${batchId}/${label}`)
  }
  return api.request<WindowVerification>(`/api/iot/batches/${batchId}/windows/${label}/verification`)
}
