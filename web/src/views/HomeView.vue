<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useApi } from '../api/client'
import { ApiError, describeProblem, type ApiProblem } from '../api/problem'
import { STORY_PAGES } from '../router'
import { useSessionStore } from '../stores/session'

const api = useApi()
const session = useSessionStore()
const router = useRouter()
const route = useRoute()
const activeMenu = computed(() => route.path)

// Connectivity check: one real call through gateway-edge to ledger (T601 acceptance).
const businessKey = ref('demo-key')
const checking = ref(false)
const result = ref<unknown>(null)
const problem = ref<ApiProblem | null>(null)

async function check() {
  checking.value = true
  result.value = null
  problem.value = null
  try {
    result.value = await api.request(`/api/ledger/history/${encodeURIComponent(businessKey.value)}`)
  } catch (e) {
    problem.value = e instanceof ApiError ? e.problem : { status: 0, title: String(e) }
  } finally {
    checking.value = false
  }
}

async function logout() {
  session.clear()
  await router.push({ name: 'login' })
}
</script>

<template>
  <el-container class="layout">
    <el-header class="header">
      <span class="brand">TrustSCF 演示</span>
      <span class="who">
        <el-tag>{{ session.roles.join(', ') || '无角色' }}</el-tag>
        <span class="caller">{{ session.callerId }}</span>
        <el-button
          link
          data-test="logout"
          @click="logout"
        >退出</el-button>
      </span>
    </el-header>
    <el-container>
      <el-aside width="180px">
        <el-menu
          :default-active="activeMenu"
          router
        >
          <el-menu-item
            v-for="page in STORY_PAGES"
            :key="page.path"
            :index="page.path"
          >
            {{ page.title }}
          </el-menu-item>
        </el-menu>
      </el-aside>
      <el-main>
        <router-view />
        <el-card
          v-if="route.name === 'overview'"
          class="check"
          shadow="never"
        >
          <template #header>
            连通性检查（经 gateway-edge 调 ledger）
          </template>
          <el-form
            inline
            @submit.prevent="check"
          >
            <el-form-item label="businessKey">
              <el-input
                v-model="businessKey"
                data-test="business-key"
                style="width: 260px"
              />
            </el-form-item>
            <el-form-item>
              <el-button
                type="primary"
                native-type="submit"
                data-test="check"
                :loading="checking"
              >
                查询链上历史
              </el-button>
            </el-form-item>
          </el-form>
          <pre
            v-if="result !== null"
            data-test="result"
          >{{ JSON.stringify(result, null, 2) }}</pre>
          <el-alert
            v-if="problem"
            data-test="problem"
            type="warning"
            :closable="false"
            :title="describeProblem(problem)"
          />
        </el-card>
      </el-main>
    </el-container>
  </el-container>
</template>

<style scoped>
.layout { min-height: 100vh; }
.header { display: flex; justify-content: space-between; align-items: center; border-bottom: 1px solid #ebeef5; }
.brand { font-weight: 600; font-size: 18px; }
.who { display: flex; align-items: center; gap: 12px; }
.caller { color: #606266; }
.check { margin-top: 24px; }
pre { background: #f5f7fa; padding: 12px; overflow: auto; }
</style>
