import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import App from './App.vue'
import { apiKey, createApiClient } from './api/client'
import { createAppRouter, installGuard } from './router'
import { useSessionStore } from './stores/session'

const app = createApp(App)
const pinia = createPinia()
app.use(pinia)
const session = useSessionStore(pinia)
const router = createAppRouter()
installGuard(router, session)

app.provide(apiKey, createApiClient({
  token: () => session.token(),
  onUnauthorized: () => {
    session.clear()
    void router.push({ name: 'login' })
  },
}))
app.use(router)
app.use(ElementPlus)
app.mount('#app')
