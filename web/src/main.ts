import { createApp } from 'vue'
import { createPinia } from 'pinia'
import { createWebHashHistory, createWebHistory } from 'vue-router'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import App from './App.vue'
import { apiKey, createApiClient } from './api/client'
import { createAppRouter, installGuard } from './router'
import { STATIC_DEMO } from './static/mode'
import { useSessionStore } from './stores/session'

async function start() {
  // The static build (T607) answers every call from a recording and routes on the hash, so any static host serves it.
  const replay = STATIC_DEMO ? (await import('./static/install')).installStaticDemo() : null

  const app = createApp(App)
  const pinia = createPinia()
  app.use(pinia)
  const session = useSessionStore(pinia)
  const router = createAppRouter(STATIC_DEMO ? createWebHashHistory() : createWebHistory())
  installGuard(router, session)

  app.provide(apiKey, createApiClient({
    token: () => session.token(),
    onUnauthorized: () => {
      session.clear()
      void router.push({ name: 'login' })
    },
    fetch: replay?.fetch,
  }))
  app.use(router)
  app.use(ElementPlus)
  app.mount('#app')
}

void start()
