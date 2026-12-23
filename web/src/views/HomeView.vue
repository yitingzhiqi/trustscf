<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ADMIN_PAGE, STORY_PAGES } from '../router'
import { useSessionStore } from '../stores/session'

const session = useSessionStore()
const router = useRouter()
const route = useRoute()
const activeMenu = computed(() => route.path)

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
          <el-divider class="divider" />
          <el-menu-item :index="ADMIN_PAGE.path">
            {{ ADMIN_PAGE.title }}
          </el-menu-item>
        </el-menu>
      </el-aside>
      <el-main>
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>

<style scoped>
.layout { min-height: 100vh; }
.header { display: flex; justify-content: space-between; align-items: center; border-bottom: 1px solid #ebeef5; }
.brand { font-weight: 600; font-size: 18px; }
.who { display: flex; align-items: center; gap: 12px; }
.divider { margin: 8px 0; }
.caller { color: #606266; }
</style>
