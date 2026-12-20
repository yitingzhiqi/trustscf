import { describe, expect, it, vi } from 'vitest'
import { createApiClient, DEMO_LOGIN_PATH } from '../src/api/client'
import { ApiError } from '../src/api/problem'

function respond(status: number, body: string, headers: Record<string, string> = {}) {
  return vi.fn<typeof globalThis.fetch>().mockResolvedValue(new Response(body.length ? body : null, { status, headers }))
}

describe('ApiClient.request', () => {
  it('sends the bearer token and parses JSON', async () => {
    const fetch = respond(200, '{"ok":true}', { 'Content-Type': 'application/json' })
    const api = createApiClient({ token: () => 'tok', onUnauthorized: vi.fn(), fetch })
    await expect(api.request('/api/ledger/x')).resolves.toEqual({ ok: true })
    const [path, init] = fetch.mock.calls[0]!
    expect(path).toBe('/api/ledger/x')
    expect((init!.headers as Record<string, string>).Authorization).toBe('Bearer tok')
  })

  it('sends JSON bodies and omits Authorization when logged out', async () => {
    const fetch = respond(204, '')
    const api = createApiClient({ token: () => null, onUnauthorized: vi.fn(), fetch })
    await expect(api.request('/api/scf/orders', { method: 'POST', body: { a: 1 } })).resolves.toBeUndefined()
    const init = fetch.mock.calls[0]![1]!
    const headers = init.headers as Record<string, string>
    expect(headers.Authorization).toBeUndefined()
    expect(headers['Content-Type']).toBe('application/json')
    expect(init.body).toBe('{"a":1}')
  })

  it.each(['https://evil.example/api/x', '//evil.example/api/x', '/auth/demo/token', 'api/x', '/api/../auth', '/api//x'])(
    'refuses %s so the token never leaves /api/', async (path) => {
      const fetch = respond(200, '{}')
      const api = createApiClient({ token: () => 'tok', onUnauthorized: vi.fn(), fetch })
      await expect(api.request(path)).rejects.toThrow('/api/')
      expect(fetch).not.toHaveBeenCalled()
    })

  it('returns originals as text and asks for text', async () => {
    const fetch = respond(200, '# 合同\n第一条', { 'Content-Type': 'text/markdown;charset=UTF-8' })
    const api = createApiClient({ token: () => 'tok', onUnauthorized: vi.fn(), fetch })
    await expect(api.request('/api/knowledge/documents/d/versions/1/content', { responseType: 'text' }))
      .resolves.toBe('# 合同\n第一条')
    expect((fetch.mock.calls[0]![1]!.headers as Record<string, string>).Accept).toBe('text/markdown, text/plain')
  })

  it('turns a problem+json error into ApiError with code and requestId', async () => {
    const fetch = respond(503, '{"type":"about:blank","title":"Service Unavailable","status":503,'
      + '"detail":"A dependency is unavailable","code":"COMMON.DEPENDENCY_UNAVAILABLE","requestId":"req-1"}',
    { 'Content-Type': 'application/problem+json' })
    const onUnauthorized = vi.fn()
    const api = createApiClient({ token: () => 'tok', onUnauthorized, fetch })
    const error = await api.request('/api/ledger/x').catch((e: unknown) => e)
    expect(error).toBeInstanceOf(ApiError)
    expect((error as ApiError).problem).toEqual({
      status: 503, title: 'Service Unavailable', code: 'COMMON.DEPENDENCY_UNAVAILABLE', requestId: 'req-1',
      detail: 'A dependency is unavailable',
    })
    expect(onUnauthorized).not.toHaveBeenCalled()
  })

  it('falls back to the status line and X-Request-Id when the error body is not JSON', async () => {
    const fetch = vi.fn<typeof globalThis.fetch>().mockResolvedValue(
      new Response('<html>bad gateway</html>', { status: 502, statusText: 'Bad Gateway', headers: { 'X-Request-Id': 'req-2' } }))
    const api = createApiClient({ token: () => 'tok', onUnauthorized: vi.fn(), fetch })
    const error = (await api.request('/api/x').catch((e: unknown) => e)) as ApiError
    expect(error.problem).toEqual({ status: 502, title: 'Bad Gateway', requestId: 'req-2' })
  })

  it('reports a network failure as status 0', async () => {
    const fetch = vi.fn<typeof globalThis.fetch>().mockRejectedValue(new TypeError('Failed to fetch'))
    const api = createApiClient({ token: () => 'tok', onUnauthorized: vi.fn(), fetch })
    const error = (await api.request('/api/x').catch((e: unknown) => e)) as ApiError
    expect(error.problem.status).toBe(0)
  })

  it('ends the session on 401', async () => {
    const fetch = respond(401, '{"title":"Unauthorized","status":401,"code":"COMMON.UNAUTHORIZED","requestId":"r"}')
    const onUnauthorized = vi.fn()
    const api = createApiClient({ token: () => 'tok', onUnauthorized, fetch })
    await expect(api.request('/api/x')).rejects.toBeInstanceOf(ApiError)
    expect(onUnauthorized).toHaveBeenCalledOnce()
  })
})

describe('ApiClient.login', () => {
  it('posts the persona to the demo login', async () => {
    const minted = { accessToken: 't', tokenType: 'Bearer', expiresIn: 900, callerId: 'BUYER-0001', roles: ['BUYER'] }
    const fetch = respond(200, JSON.stringify(minted))
    const api = createApiClient({ token: () => null, onUnauthorized: vi.fn(), fetch })
    await expect(api.login('BUYER')).resolves.toEqual(minted)
    const [path, init] = fetch.mock.calls[0]!
    expect(path).toBe(DEMO_LOGIN_PATH)
    expect(init!.method).toBe('POST')
    expect(init!.body).toBe('{"persona":"BUYER"}')
  })

  it('rejects with the problem when the gateway refuses', async () => {
    const fetch = respond(401, '{"title":"Unauthorized","status":401,"code":"COMMON.UNAUTHORIZED","requestId":"r9"}')
    const onUnauthorized = vi.fn()
    const api = createApiClient({ token: () => null, onUnauthorized, fetch })
    const error = (await api.login('FUNDER').catch((e: unknown) => e)) as ApiError
    expect(error.problem.requestId).toBe('r9')
    expect(onUnauthorized).not.toHaveBeenCalled()
  })
})
