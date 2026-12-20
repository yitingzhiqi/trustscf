import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory } from 'vue-router'
import ElementPlus, { ElMessage } from 'element-plus'
import App from '../src/App.vue'
import { apiKey, type ApiClient } from '../src/api/client'
import { ApiError } from '../src/api/problem'
import { createAppRouter, installGuard } from '../src/router'
import { useSessionStore } from '../src/stores/session'

const minted = { accessToken: 'tok', tokenType: 'Bearer', expiresIn: 900, callerId: 'BUYER-0001', roles: ['BUYER'] }

async function mountApp(api: ApiClient, path: string) {
  const pinia = createPinia()
  setActivePinia(pinia)
  const session = useSessionStore()
  const router = createAppRouter(createMemoryHistory())
  installGuard(router, session)
  await router.push(path)
  const wrapper = mount(App, {
    global: { plugins: [pinia, router, ElementPlus], provide: { [apiKey as symbol]: api } },
  })
  await flushPromises()
  return { wrapper, router, session }
}

function fakeApi(overrides: Partial<ApiClient> = {}): ApiClient {
  return {
    request: vi.fn().mockResolvedValue({}),
    login: vi.fn().mockResolvedValue(minted),
    ...overrides,
  } as ApiClient
}

describe('LoginView', () => {
  beforeEach(() => sessionStorage.clear())

  it('logs in with the clicked persona and opens the overview', async () => {
    const api = fakeApi()
    const { wrapper, router, session } = await mountApp(api, '/login')
    await wrapper.get('[data-persona="BUYER"]').trigger('click')
    await flushPromises()
    expect(api.login).toHaveBeenCalledWith('BUYER')
    expect(session.callerId).toBe('BUYER-0001')
    // The overview is a lazily loaded route: wait for the navigation to finish.
    await vi.waitFor(() => expect(router.currentRoute.value.path).toBe('/'))
  })

  it('returns to the page the user was going to', async () => {
    const { wrapper, router } = await mountApp(fakeApi(), '/knowledge')
    await wrapper.get('[data-persona="FUNDER"]').trigger('click')
    await flushPromises()
    await vi.waitFor(() => expect(router.currentRoute.value.path).toBe('/knowledge'))
  })

  it('shows the requestId when the gateway refuses', async () => {
    const error = vi.spyOn(ElMessage, 'error')
    const api = fakeApi({
      login: vi.fn().mockRejectedValue(new ApiError({ status: 401, title: 'Unauthorized', code: 'COMMON.UNAUTHORIZED', requestId: 'req-7' })),
    })
    const { wrapper, router, session } = await mountApp(api, '/login')
    await wrapper.get('[data-persona="SUPPLIER"]').trigger('click')
    await flushPromises()
    expect(error).toHaveBeenCalledWith(expect.stringContaining('requestId req-7'))
    expect(session.token()).toBeNull()
    expect(router.currentRoute.value.name).toBe('login')
  })
})

describe('HomeView', () => {
  beforeEach(() => {
    sessionStorage.clear()
    setActivePinia(createPinia())
    useSessionStore().start(minted)
  })

  it('calls ledger through the gateway and shows the answer', async () => {
    const api = fakeApi({ request: vi.fn().mockResolvedValue([{ businessKey: 'k/1', valid: true }]) })
    const { wrapper } = await mountApp(api, '/')
    await wrapper.get('input[data-test="business-key"]').setValue('k/1')
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(api.request).toHaveBeenCalledWith('/api/ledger/history/k%2F1')
    expect(wrapper.get('[data-test="result"]').text()).toContain('"valid": true')
  })

  it('shows the platform error with its requestId', async () => {
    const api = fakeApi({
      request: vi.fn().mockRejectedValue(new ApiError({ status: 404, title: 'Not Found', code: 'COMMON.NOT_FOUND', requestId: 'req-404' })),
    })
    const { wrapper } = await mountApp(api, '/')
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(wrapper.get('[data-test="problem"]').text()).toContain('requestId req-404')
  })

  it('logs out back to the login page', async () => {
    const { wrapper, router, session } = await mountApp(fakeApi(), '/risk-agent')
    expect(wrapper.text()).toContain('本页由 T604 实现')
    await wrapper.get('[data-test="logout"]').trigger('click')
    await flushPromises()
    expect(session.token()).toBeNull()
    expect(router.currentRoute.value.name).toBe('login')
  })
})
