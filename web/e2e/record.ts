import { appendFileSync } from 'node:fs'
import { test as base } from '@playwright/test'

/**
 * Recorder for the static demo (T607). When TRUSTSCF_E2E_HAR names a file, every /api and /auth exchange the
 * pages make is appended to it as one JSON line, in the order the requests were sent. The file holds the demo
 * tokens (15 minutes, throwaway environment): web/scripts/build-static-fixtures.mjs drops them and keeps only
 * which persona sent what. Without the variable this is Playwright's own `test`.
 */
const HAR = process.env.TRUSTSCF_E2E_HAR

/** Ordered across runs too (one file can hold the smoke test and a later run of the tour): microseconds since 1970. */
let last = 0
function nextSequence(): number {
  last = Math.max(last + 1, Date.now() * 1000)
  return last
}

export const test = base.extend<{ recorder: void }>({
  recorder: [async ({ page }, use) => {
    if (!HAR) {
      await use()
      return
    }
    const order = new Map<object, number>()
    page.on('request', (request) => order.set(request, nextSequence()))
    page.on('requestfinished', async (request) => {
      const url = new URL(request.url())
      if (!url.pathname.startsWith('/api/') && !url.pathname.startsWith('/auth/')) return
      const response = await request.response()
      if (!response) return
      let body = ''
      try {
        body = await response.text()
      } catch {
        return
      }
      appendFileSync(HAR, JSON.stringify({
        seq: order.get(request),
        at: Date.now(),
        method: request.method(),
        path: url.pathname + url.search,
        authorization: request.headers().authorization ?? null,
        requestBody: request.postData(),
        status: response.status(),
        contentType: response.headers()['content-type'] ?? null,
        body,
      }) + '\n')
    })
    await use()
  }, { auto: true }],
})

/** Puts a point on the recorded timeline for something that happens outside the pages (the operator's confirmation). */
export function mark(marker: string): void {
  if (HAR) appendFileSync(HAR, JSON.stringify({ seq: nextSequence(), at: Date.now(), marker }) + '\n')
}

export { expect } from '@playwright/test'
