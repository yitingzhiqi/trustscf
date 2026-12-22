<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useApi, type Persona } from '../api/client'
import { ApiError, describeProblem } from '../api/problem'
import { ADMIN_PAGE } from '../router'
import { useSessionStore } from '../stores/session'

const personas: { persona: Persona, label: string, callerId: string, hint: string }[] = [
  { persona: 'BUYER', label: '买方', callerId: 'BUYER-0001', hint: '收货、确认应收' },
  { persona: 'SUPPLIER', label: '供应商', callerId: 'SUPPLIER-0001', hint: '发货、申请融资' },
  { persona: 'FUNDER', label: '资金方', callerId: 'FUNDER-0001', hint: '审批、确认放款' },
  { persona: 'OPERATOR', label: '运维', callerId: 'OPERATOR-0001', hint: '只看后台管理：用量、缓存、失败消息；不能看订单，也不能放款' },
]

const api = useApi()
const session = useSessionStore()
const router = useRouter()
const route = useRoute()
const pending = ref<Persona | null>(null)

async function login(persona: Persona) {
  pending.value = persona
  try {
    session.start(await api.login(persona))
    const redirect = typeof route.query.redirect === 'string' && route.query.redirect.startsWith('/')
      && !route.query.redirect.startsWith('//') ? route.query.redirect : '/'
    // Operators may not read the story's records, so the overview would only show them refusals.
    await router.push(persona === 'OPERATOR' && redirect === '/' ? ADMIN_PAGE.path : redirect)
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? `登录失败：${describeProblem(e.problem)}` : '登录失败')
  } finally {
    pending.value = null
  }
}
</script>

<template>
  <div class="login">
    <el-card class="login-card">
      <template #header>
        <h1>TrustSCF 演示</h1>
        <p class="subtitle">
          选择一个演示角色登录（令牌 15 分钟有效，关闭标签页即失效）
        </p>
      </template>
      <div class="personas">
        <el-button
          v-for="p in personas"
          :key="p.persona"
          :data-persona="p.persona"
          :loading="pending === p.persona"
          :disabled="pending !== null && pending !== p.persona"
          type="primary"
          size="large"
          plain
          @click="login(p.persona)"
        >
          {{ p.label }} {{ p.callerId }}
        </el-button>
      </div>
      <ul class="hints">
        <li
          v-for="p in personas"
          :key="p.persona"
        >
          {{ p.label }}：{{ p.hint }}
        </li>
      </ul>
    </el-card>
  </div>
</template>

<style scoped>
.login { display: flex; justify-content: center; align-items: center; min-height: 100vh; background: #f5f7fa; }
.login-card { width: 520px; }
h1 { margin: 0; font-size: 22px; }
.subtitle { margin: 8px 0 0; color: #909399; font-size: 13px; }
.personas { display: flex; flex-direction: column; gap: 12px; }
.personas .el-button + .el-button { margin-left: 0; }
.hints { margin: 16px 0 0; padding-left: 18px; color: #606266; font-size: 13px; }
</style>
