import { describe, expect, it, vi } from 'vitest'
import type { ApiClient } from '../src/api/client'
import { iot, verifyWindow, windowLabel, type BatchWindow } from '../src/api/iot'
import { ledger } from '../src/api/ledger'
import { scf } from '../src/api/scf'

function fakeApi() {
  const request = vi.fn().mockResolvedValue({})
  return { api: { request, login: vi.fn() } as unknown as ApiClient, request }
}

const window: BatchWindow = {
  windowStart: '2026-12-09T08:00:00Z', windowEnd: '2026-12-09T08:01:00Z', anchorKey: 'IOT:dev:BATCH-00000:20261209T0800Z',
  merkleRoot: 'ab', readings: 3, deviceCount: 2, temperatureMin: 3, temperatureMax: 6, temperatureAvg: 4,
  excursionReadings: 0, anchorStatus: 'SUCCEEDED',
}

describe('scf-core calls', () => {
  it('sends commands as POST with the idempotency key', async () => {
    const { api, request } = fakeApi()
    await scf.approve(api, 'key-1', '22', '33')
    expect(request).toHaveBeenCalledWith('/api/scf/receivables/22/financings/33/approval',
      { method: 'POST', body: {}, headers: { 'Idempotency-Key': 'key-1' } })
  })

  it('refuses ids that are not snowflake numbers', () => {
    const { api } = fakeApi()
    expect(() => scf.getOrder(api, '1/../2')).toThrow()
    expect(() => scf.getReceivable(api, '')).toThrow()
  })
})

describe('iot-ingest and ledger calls', () => {
  it('builds the window and verification paths from validated parts', async () => {
    const { api, request } = fakeApi()
    await iot.windows(api, 'BATCH-00000')
    expect(request).toHaveBeenLastCalledWith('/api/iot/batches/BATCH-00000/windows')
    expect(windowLabel(window)).toBe('20261209T0800Z')
    await verifyWindow(api, 'BATCH-00000', window)
    expect(request).toHaveBeenLastCalledWith('/api/iot/batches/BATCH-00000/windows/20261209T0800Z/verification')
    expect(() => iot.windows(api, 'BATCH/../x')).toThrow()
    expect(() => verifyWindow(api, 'BATCH-00000', { ...window, anchorKey: 'IOT:dev:B:../x' })).toThrow()
  })

  it('encodes ledger business keys', async () => {
    const { api, request } = fakeApi()
    await ledger.history(api, 'FIN-33:DISBURSED')
    expect(request).toHaveBeenCalledWith('/api/ledger/history/FIN-33%3ADISBURSED')
  })
})
