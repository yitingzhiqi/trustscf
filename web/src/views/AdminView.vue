<script setup lang="ts">
import { computed, ref } from 'vue'
import { STATIC_DEMO } from '../static/mode'
import { useSessionStore } from '../stores/session'
import FailedMessagesTab from './admin/FailedMessagesTab.vue'
import UsageTabs from './admin/UsageTabs.vue'

const session = useSessionStore()
const isOperator = computed(() => session.roles.includes('OPERATOR'))
const section = ref<'usage' | 'messages'>('usage')
</script>

<template>
  <div class="admin">
    <h2>后台管理</h2>
    <p class="muted">
      给平台运维用：模型花了多少钱、缓存省了多少、哪些上链消息停下来等人处理。每个接口都由服务端检查运维角色。
    </p>
    <el-alert
      v-if="!isOperator"
      data-test="not-operator"
      type="info"
      :closable="false"
      title="后台管理只对运维开放"
      description="退出后用「运维」角色登录。其他角色直接调这些接口会得到 403。"
    />
    <template v-else>
      <el-alert
        v-if="STATIC_DEMO"
        data-test="sample-data"
        type="warning"
        :closable="false"
        title="这一页是虚构的示例数据"
        description="与其他页面不同，这里不是录制的接口返回。重放和丢弃只在当前页面里模拟，刷新后恢复原样。"
      />
      <el-tabs v-model="section">
        <el-tab-pane
          label="模型用量与缓存"
          name="usage"
        >
          <UsageTabs />
        </el-tab-pane>
        <el-tab-pane
          label="失败消息"
          name="messages"
          lazy
        >
          <FailedMessagesTab />
        </el-tab-pane>
      </el-tabs>
    </template>
  </div>
</template>

<style scoped>
.muted { color: #909399; }
.el-tabs { margin-top: 12px; }
</style>
