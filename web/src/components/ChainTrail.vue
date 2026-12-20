<script setup lang="ts">
import { ref, watch } from 'vue'
import { useApi } from '../api/client'
import { ledger, type LedgerEvent } from '../api/ledger'
import { ApiError, describeProblem } from '../api/problem'

/** What the chain holds for a few business keys: hashes, state changes and block numbers, never originals. */
const props = defineProps<{ keys: { label: string, key: string }[] }>()

interface Trail {
  label: string
  key: string
  events: LedgerEvent[]
  error?: string
}

const api = useApi()
const trails = ref<Trail[]>([])
const loading = ref(false)

async function load() {
  loading.value = true
  try {
    trails.value = await Promise.all(props.keys.map(async ({ label, key }): Promise<Trail> => {
      try {
        return { label, key, events: await ledger.history(api, key) }
      } catch (e) {
        return { label, key, events: [], error: e instanceof ApiError ? describeProblem(e.problem) : String(e) }
      }
    }))
  } finally {
    loading.value = false
  }
}

function describe(event: LedgerEvent): string {
  if (event.kind === 'STATE_CHANGE') return `${event.from} → ${event.to}`
  return `哈希 ${event.hash?.slice(0, 16) ?? ''}…`
}

watch(() => props.keys.map((k) => k.key).join('|'), () => { void load() }, { immediate: true })
defineExpose({ load })
</script>

<template>
  <el-card
    shadow="never"
    class="chain"
  >
    <template #header>
      <div class="head">
        <span>链上留痕</span>
        <el-button
          size="small"
          data-test="chain-refresh"
          :loading="loading"
          @click="load"
        >
          刷新
        </el-button>
      </div>
    </template>
    <p
      v-if="keys.length === 0"
      class="muted"
    >
      还没有上链的业务键。
    </p>
    <div
      v-for="trail in trails"
      :key="trail.key"
      class="trail"
      data-test="trail"
    >
      <div class="title">
        {{ trail.label }} <code>{{ trail.key }}</code>
      </div>
      <p
        v-if="trail.error"
        class="muted"
      >
        {{ trail.error }}
      </p>
      <p
        v-else-if="trail.events.length === 0"
        class="muted"
      >
        尚未上链（outbox 异步投递，稍后刷新）
      </p>
      <el-timeline v-else>
        <el-timeline-item
          v-for="(event, i) in trail.events"
          :key="i"
          :timestamp="`区块 ${event.blockNumber} · ${event.timestamp}`"
        >
          {{ describe(event) }}
        </el-timeline-item>
      </el-timeline>
    </div>
  </el-card>
</template>

<style scoped>
.head { display: flex; justify-content: space-between; align-items: center; }
.trail { margin-bottom: 12px; }
.title { font-weight: 500; margin-bottom: 8px; }
.muted { color: #909399; margin: 4px 0 8px; }
code { font-size: 12px; background: #f5f7fa; padding: 1px 4px; }
</style>
