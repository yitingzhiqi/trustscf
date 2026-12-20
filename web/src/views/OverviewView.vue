<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { useApi } from '../api/client'
import { BATCH_ID, iot } from '../api/iot'
import { ApiError, type ApiProblem } from '../api/problem'
import { reconcile } from '../api/reconcile'
import { loadRiskState, riskAgent, type Proposal } from '../api/riskAgent'
import { scf } from '../api/scf'
import { loadFlow, PERSONA_LABEL, personaOf } from '../financing/flow'
import { buildTimeline, type Loaded, type OverviewData, type Stage } from '../overview/timeline'
import { useSessionStore } from '../stores/session'

const api = useApi()
const session = useSessionStore()
const persona = computed(() => personaOf(session.roles))

// Defaults come from this tab's financing flow; any shipment can be loaded by its ids.
const flow = loadFlow()
const form = reactive({
  orderId: flow.order?.id ?? '',
  receivableId: flow.receivable?.id ?? '',
  financingId: flow.financing?.id ?? '',
})

const none = <T>(): Loaded<T> => ({ value: null })
const data = ref<OverviewData | null>(null)
const loading = ref(false)
let generation = 0

/** Absent ids give "not yet"; a failed read is kept with its problem so the stage can say why it is hidden. */
async function read<T>(id: string, fetch: () => Promise<T | null>): Promise<Loaded<T>> {
  if (!id) return none<T>()
  try {
    return { value: await fetch() }
  } catch (e) {
    const problem: ApiProblem = e instanceof ApiError ? e.problem : { status: 0, title: String(e) }
    return { value: null, problem }
  }
}

async function load() {
  const gen = ++generation
  loading.value = true
  const ids = { ...form }
  try {
    const [order, receivable, financing] = await Promise.all([
      read(ids.orderId, () => scf.getOrder(api, ids.orderId)),
      read(ids.receivableId, () => scf.getReceivable(api, ids.receivableId)),
      read(ids.financingId && ids.receivableId ? ids.financingId : '',
        () => scf.getFinancing(api, ids.receivableId, ids.financingId)),
    ])
    const batch = order.value?.batchNo && BATCH_ID.test(order.value.batchNo) ? order.value.batchNo : ''
    const proposalId = loadRiskState().proposalId ?? ''
    const [windows, recon, proposal] = await Promise.all([
      read(batch, () => iot.windows(api, batch)),
      read(batch, () => reconcile.latestRun(api, batch)),
      // Only funders may read proposals; for anyone else the stage simply leaves the advice out.
      persona.value === 'FUNDER' ? read(proposalId, () => riskAgent.proposal(api, proposalId)) : none<Proposal>(),
    ])
    if (gen !== generation) return
    data.value = { order, receivable, financing, windows, recon, proposal: proposal.problem ? none<Proposal>() : proposal }
  } finally {
    if (gen === generation) loading.value = false
  }
}
if (form.orderId) void load()

const stages = computed<Stage[]>(() => (data.value ? buildTimeline(data.value) : []))
const done = computed(() => stages.value.filter((s) => s.state === 'done').length)

const STATE: Record<Stage['state'], { type: 'success' | 'primary' | 'info' | 'danger', text: string }> = {
  done: { type: 'success', text: '完成' },
  active: { type: 'primary', text: '进行中' },
  todo: { type: 'info', text: '未开始' },
  error: { type: 'danger', text: '异常' },
}
</script>

<template>
  <div class="overview">
    <h2>总览：一批冷链水果的全过程</h2>
    <p class="muted">
      从发货、读数上链、收货、确权、融资到结清与四方对账，状态全部实时读自各服务（经 gateway-edge），本页不发任何命令。
      当前身份：{{ persona ? PERSONA_LABEL[persona] : '无演示角色' }}。
    </p>
    <el-card shadow="never">
      <el-form
        inline
        @submit.prevent="load"
      >
        <el-form-item label="订单号">
          <el-input
            v-model="form.orderId"
            data-test="order-id"
            style="width: 190px"
          />
        </el-form-item>
        <el-form-item label="应收号">
          <el-input
            v-model="form.receivableId"
            data-test="receivable-id"
            style="width: 190px"
          />
        </el-form-item>
        <el-form-item label="融资号">
          <el-input
            v-model="form.financingId"
            data-test="financing-id"
            style="width: 190px"
          />
        </el-form-item>
        <el-form-item>
          <el-button
            type="primary"
            native-type="submit"
            data-test="load"
            :loading="loading"
            :disabled="!form.orderId"
          >
            载入
          </el-button>
        </el-form-item>
      </el-form>
      <p
        v-if="!data && !form.orderId"
        class="muted"
        data-test="empty"
      >
        本标签页还没有走过「应收与融资」流程：先去那一页下单，或在上面填订单号、应收号、融资号。
      </p>
    </el-card>

    <el-card
      v-if="data"
      shadow="never"
      class="timeline"
      data-test="timeline"
    >
      <template #header>
        进度 {{ done }} / {{ stages.length }}
      </template>
      <el-timeline>
        <el-timeline-item
          v-for="stage in stages"
          :key="stage.id"
          :type="STATE[stage.state].type"
          :hollow="stage.state === 'todo'"
          size="large"
        >
          <div
            class="stage"
            :data-test="`stage-${stage.id}`"
            :data-state="stage.state"
          >
            <strong>{{ stage.title }}</strong>
            <el-tag
              size="small"
              :type="STATE[stage.state].type"
            >
              {{ STATE[stage.state].text }}
            </el-tag>
            <router-link :to="stage.page">
              查看
            </router-link>
            <div class="detail">
              {{ stage.detail }}
            </div>
          </div>
        </el-timeline-item>
      </el-timeline>
    </el-card>
  </div>
</template>

<style scoped>
.timeline { margin-top: 16px; }
.stage { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
.detail { flex-basis: 100%; color: #606266; }
.muted { color: #909399; }
</style>
