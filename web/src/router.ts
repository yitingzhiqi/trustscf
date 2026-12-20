import { createRouter, createWebHistory, type RouteRecordRaw, type Router, type RouterHistory } from 'vue-router'
import type { useSessionStore } from './stores/session'

/** Story pages from the P6 plan, in story order. */
export const STORY_PAGES = [
  { path: '/', name: 'overview', title: '总览', task: 'T604' },
  { path: '/iot', name: 'iot', title: '设备与上链', task: 'T602' },
  { path: '/financing', name: 'financing', title: '应收与融资', task: 'T602' },
  { path: '/reconcile', name: 'reconcile', title: '四方对账', task: 'T603' },
  { path: '/knowledge', name: 'knowledge', title: '文档问答', task: 'T603' },
  { path: '/risk-agent', name: 'risk-agent', title: '风控 Agent', task: 'T604' },
] as const

/** Pages that exist so far; the rest stay placeholders until their task lands. */
const PAGE_VIEWS: Partial<Record<(typeof STORY_PAGES)[number]['name'], () => Promise<unknown>>> = {
  iot: () => import('./views/IotView.vue'),
  financing: () => import('./views/FinancingView.vue'),
  reconcile: () => import('./views/ReconcileView.vue'),
  knowledge: () => import('./views/KnowledgeView.vue'),
}

export const routes: RouteRecordRaw[] = [
  { path: '/login', name: 'login', component: () => import('./views/LoginView.vue'), meta: { public: true } },
  {
    path: '/',
    component: () => import('./views/HomeView.vue'),
    children: STORY_PAGES.map((page) => {
      const view = PAGE_VIEWS[page.name]
      return {
        path: page.path === '/' ? '' : page.path.slice(1),
        name: page.name,
        component: view ?? (() => import('./views/PlaceholderView.vue')),
        props: view ? false : { title: page.title, task: page.task },
      }
    }),
  },
  { path: '/:pathMatch(.*)*', redirect: '/' },
]

/** Like Spring Security's filter chain: every navigation passes here before a page renders. */
export function installGuard(router: Router, session: ReturnType<typeof useSessionStore>): void {
  router.beforeEach((to) => {
    const loggedIn = session.token() !== null
    if (to.meta.public) {
      return loggedIn && to.name === 'login' ? { path: '/' } : true
    }
    return loggedIn ? true : { name: 'login', query: { redirect: to.fullPath } }
  })
}

export function createAppRouter(history: RouterHistory = createWebHistory()): Router {
  return createRouter({ history, routes })
}
