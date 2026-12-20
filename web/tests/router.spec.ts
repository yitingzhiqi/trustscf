import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory } from 'vue-router'
import { createAppRouter, installGuard } from '../src/router'
import { useSessionStore } from '../src/stores/session'

const minted = { accessToken: 'tok', tokenType: 'Bearer', expiresIn: 900, callerId: 'FUNDER-0001', roles: ['FUNDER'] }

function setup() {
  const session = useSessionStore()
  const router = createAppRouter(createMemoryHistory())
  installGuard(router, session)
  return { session, router }
}

describe('route guard', () => {
  beforeEach(() => {
    sessionStorage.clear()
    setActivePinia(createPinia())
  })

  it('sends anonymous visitors to the login page and remembers where they were going', async () => {
    const { router } = setup()
    await router.push('/financing')
    expect(router.currentRoute.value.name).toBe('login')
    expect(router.currentRoute.value.query.redirect).toBe('/financing')
  })

  it('lets a logged-in user through and keeps them away from the login page', async () => {
    const { router, session } = setup()
    session.start(minted)
    await router.push('/reconcile')
    expect(router.currentRoute.value.name).toBe('reconcile')
    await router.push('/login')
    expect(router.currentRoute.value.path).toBe('/')
  })

  it('treats an expired session as logged out', async () => {
    const { router, session } = setup()
    session.start(minted, Date.now() - 901_000)
    await router.push('/')
    expect(router.currentRoute.value.name).toBe('login')
  })
})
