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

/** Not part of the story: usage, cache and failed messages for operators (T621). */
export const ADMIN_PAGE = { path: '/admin', name: 'admin', title: '后台管理' } as const

/** One view per story page (T602–T604). */
const PAGE_VIEWS: Record<(typeof STORY_PAGES)[number]['name'], () => Promise<unknown>> = {
  overview: () => import('./views/OverviewView.vue'),
  iot: () => import('./views/IotView.vue'),
  financing: () => import('./views/FinancingView.vue'),
  reconcile: () => import('./views/ReconcileView.vue'),
  knowledge: () => import('./views/KnowledgeView.vue'),
  'risk-agent': () => import('./views/RiskAgentView.vue'),
}

export const routes: RouteRecordRaw[] = [
  { path: '/login', name: 'login', component: () => import('./views/LoginView.vue'), meta: { public: true } },
  {
    path: '/',
    component: () => import('./views/HomeView.vue'),
    children: [
      ...STORY_PAGES.map((page) => ({
        path: page.path === '/' ? '' : page.path.slice(1),
        name: page.name,
        component: PAGE_VIEWS[page.name],
      })),
      { path: ADMIN_PAGE.path.slice(1), name: ADMIN_PAGE.name, component: () => import('./views/AdminView.vue') },
    ],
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
