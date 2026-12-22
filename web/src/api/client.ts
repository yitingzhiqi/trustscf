import { inject, type InjectionKey } from 'vue'
import { ApiError, NETWORK_PROBLEM, readProblem } from './problem'
import type { DemoTokenResponse } from '../stores/session'

/** Personas offered by gateway-edge's demo login (ADR-0010, T601). */
export type Persona = 'BUYER' | 'SUPPLIER' | 'FUNDER' | 'OPERATOR'

export const DEMO_LOGIN_PATH = '/auth/demo/token'

export interface ApiClientDeps {
  /** Current bearer token, or null when logged out or expired. */
  token: () => string | null
  /** Called on a 401 from the gateway: the session is over (expired, key rotated, ...). */
  onUnauthorized: () => void
  fetch?: typeof fetch
}

export interface RequestOptions {
  method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'
  body?: unknown
  headers?: Record<string, string>
  /** 'text' for originals such as knowledge documents (text/markdown); default 'json'. */
  responseType?: 'json' | 'text'
}

export interface ApiClient {
  /** Calls gateway-edge. Only relative paths under /api/ are accepted, so the token never leaves the origin. */
  request<T>(path: string, options?: RequestOptions): Promise<T>
  /** One-click demo login; returns what the gateway minted. */
  login(persona: Persona): Promise<DemoTokenResponse>
}

async function send(doFetch: typeof fetch, path: string, init: RequestInit): Promise<Response> {
  try {
    return await doFetch(path, init)
  } catch {
    throw new ApiError({ ...NETWORK_PROBLEM })
  }
}

async function json<T>(response: Response): Promise<T> {
  if (response.status === 204) return undefined as T
  const body = await response.text()
  return (body.length === 0 ? undefined : JSON.parse(body)) as T
}

export function createApiClient(deps: ApiClientDeps): ApiClient {
  const doFetch = deps.fetch ?? ((input, init) => globalThis.fetch(input, init))

  return {
    async request<T>(path: string, options: RequestOptions = {}): Promise<T> {
      if (!path.startsWith('/api/') || path.includes('//') || path.includes('..')) {
        throw new Error(`API paths must be relative and start with /api/: ${path}`)
      }
      const accept = options.responseType === 'text' ? 'text/markdown, text/plain' : 'application/json'
      const headers: Record<string, string> = { Accept: accept, ...options.headers }
      const token = deps.token()
      if (token) headers.Authorization = `Bearer ${token}`
      let body: string | undefined
      if (options.body !== undefined) {
        headers['Content-Type'] = 'application/json'
        body = JSON.stringify(options.body)
      }
      const response = await send(doFetch, path, { method: options.method ?? 'GET', headers, body })
      if (!response.ok) {
        const problem = await readProblem(response)
        if (response.status === 401) deps.onUnauthorized()
        throw new ApiError(problem)
      }
      return options.responseType === 'text' ? ((await response.text()) as T) : json<T>(response)
    },

    async login(persona: Persona): Promise<DemoTokenResponse> {
      const response = await send(doFetch, DEMO_LOGIN_PATH, {
        method: 'POST',
        headers: { Accept: 'application/json', 'Content-Type': 'application/json' },
        body: JSON.stringify({ persona }),
      })
      if (!response.ok) throw new ApiError(await readProblem(response))
      return json<DemoTokenResponse>(response)
    },
  }
}

export const apiKey: InjectionKey<ApiClient> = Symbol('api')

export function useApi(): ApiClient {
  const api = inject(apiKey)
  if (!api) throw new Error('ApiClient is not provided')
  return api
}
