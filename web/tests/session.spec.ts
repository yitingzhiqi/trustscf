import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { STORAGE_KEY, useSessionStore } from '../src/stores/session'

const minted = { accessToken: 'tok', tokenType: 'Bearer', expiresIn: 900, callerId: 'BUYER-0001', roles: ['BUYER'] }

describe('session store', () => {
  beforeEach(() => {
    sessionStorage.clear()
    localStorage.clear()
    setActivePinia(createPinia())
  })

  it('keeps the token in sessionStorage only', () => {
    useSessionStore().start(minted, 1_000)
    expect(JSON.parse(sessionStorage.getItem(STORAGE_KEY)!)).toEqual({
      token: 'tok', callerId: 'BUYER-0001', roles: ['BUYER'], expiresAt: 901_000,
    })
    expect(localStorage.length).toBe(0)
    expect(document.cookie).toBe('')
  })

  it('survives a reload of the tab', () => {
    useSessionStore().start(minted)
    setActivePinia(createPinia())
    const reloaded = useSessionStore()
    expect(reloaded.token()).toBe('tok')
    expect(reloaded.callerId).toBe('BUYER-0001')
  })

  it('treats an expired token as logged out and forgets it', () => {
    const store = useSessionStore()
    store.start(minted, 0)
    expect(store.token(899_999)).toBe('tok')
    expect(store.token(900_000)).toBeNull()
    expect(sessionStorage.getItem(STORAGE_KEY)).toBeNull()
  })

  it('drops a corrupt stored session', () => {
    sessionStorage.setItem(STORAGE_KEY, '{not json')
    expect(useSessionStore().token()).toBeNull()
    expect(sessionStorage.getItem(STORAGE_KEY)).toBeNull()
  })

  it('clears on logout', () => {
    const store = useSessionStore()
    store.start(minted)
    store.clear()
    expect(store.token()).toBeNull()
    expect(sessionStorage.getItem(STORAGE_KEY)).toBeNull()
  })
})
