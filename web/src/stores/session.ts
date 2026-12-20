import { defineStore } from 'pinia'
import { computed, ref } from 'vue'

/** What gateway-edge's demo login returns (POST /auth/demo/token, ADR-0010). */
export interface DemoTokenResponse {
  accessToken: string
  tokenType: string
  expiresIn: number
  callerId: string
  roles: string[]
}

export interface Session {
  token: string
  callerId: string
  roles: string[]
  /** Epoch milliseconds after which the token is no longer accepted. */
  expiresAt: number
}

/** sessionStorage only: the token dies with the tab and never goes into a cookie or localStorage (ADR-0031). */
export const STORAGE_KEY = 'trustscf.session'

function load(): Session | null {
  const raw = sessionStorage.getItem(STORAGE_KEY)
  if (!raw) return null
  try {
    const value = JSON.parse(raw) as Partial<Session>
    if (typeof value.token === 'string' && typeof value.callerId === 'string'
      && Array.isArray(value.roles) && typeof value.expiresAt === 'number') {
      return { token: value.token, callerId: value.callerId, roles: value.roles, expiresAt: value.expiresAt }
    }
  } catch {
    // Corrupt entry: treated as logged out below.
  }
  sessionStorage.removeItem(STORAGE_KEY)
  return null
}

export const useSessionStore = defineStore('session', () => {
  const session = ref<Session | null>(load())

  /** True while there is a token that has not expired yet (checked at call time, not cached). */
  function isActive(now: number = Date.now()): boolean {
    return session.value !== null && now < session.value.expiresAt
  }

  const callerId = computed(() => session.value?.callerId ?? null)
  const roles = computed(() => session.value?.roles ?? [])

  /** The bearer token, or null when logged out or expired (an expired session is cleared). */
  function token(now: number = Date.now()): string | null {
    if (!isActive(now)) {
      if (session.value !== null) clear()
      return null
    }
    return session.value!.token
  }

  function start(response: DemoTokenResponse, now: number = Date.now()): void {
    session.value = {
      token: response.accessToken,
      callerId: response.callerId,
      roles: [...response.roles],
      expiresAt: now + response.expiresIn * 1000,
    }
    sessionStorage.setItem(STORAGE_KEY, JSON.stringify(session.value))
  }

  function clear(): void {
    session.value = null
    sessionStorage.removeItem(STORAGE_KEY)
  }

  return { session, callerId, roles, isActive, token, start, clear }
})
