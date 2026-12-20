<script setup lang="ts">
import { computed, ref } from 'vue'
import { useApi } from '../api/client'
import { iot, verifyWindow, windowLabel, type BatchWindow, type BatchWindows, type WindowVerification } from '../api/iot'
import { ApiError, describeProblem, type ApiProblem } from '../api/problem'
import ChainTrail from '../components/ChainTrail.vue'
import TemperatureChart from '../components/TemperatureChart.vue'

const api = useApi()

const batchId = ref('BATCH-00000')
const data = ref<BatchWindows | null>(null)
const loading = ref(false)
const problem = ref<ApiProblem | null>(null)
const selected = ref<BatchWindow | null>(null)

/** Results of "校验原文" by anchor key, so each row keeps its last answer. */
const verifications = ref<Record<string, WindowVerification | ApiProblem>>({})
const verifying = ref<string | null>(null)

const totals = computed(() => {
  const windows = data.value?.windows ?? []
  return {
    windows: windows.length,
    readings: windows.reduce((sum, w) => sum + w.readings, 0),
    excursions: windows.reduce((sum, w) => sum + w.excursionReadings, 0),
    anchored: windows.filter((w) => w.anchorStatus === 'SUCCEEDED').length,
  }
})

const trailKeys = computed(() => (selected.value ? [{ label: `窗口 ${windowLabel(selected.value)}`, key: selected.value.anchorKey }] : []))

function asProblem(e: unknown): ApiProblem {
  return e instanceof ApiError ? e.problem : { status: 0, title: String(e) }
}

async function load() {
  loading.value = true
  problem.value = null
  data.value = null
  selected.value = null
  verifications.value = {}
  try {
    data.value = await iot.windows(api, batchId.value.trim())
    selected.value = data.value.windows[0] ?? null
  } catch (e) {
    problem.value = asProblem(e)
  } finally {
    loading.value = false
  }
}

async function verify(window: BatchWindow) {
  verifying.value = window.anchorKey
  try {
    verifications.value[window.anchorKey] = await verifyWindow(api, data.value!.batchId, window)
  } catch (e) {
    verifications.value[window.anchorKey] = asProblem(e)
  } finally {
    verifying.value = null
  }
}

function isVerification(value: WindowVerification | ApiProblem | undefined): value is WindowVerification {
  return value !== undefined && 'anchorKey' in value
}

const STATUS_TEXT: Record<WindowVerification['status'], string> = {
  MATCH: '原文与链上一致',
  MISMATCH: '原文被改过：重算的根与链上不一致',
  NOT_ANCHORED: '链上没有这个窗口',
  OBJECT_MISSING: '对象存储里找不到原文',
}

function short(hash: string | null): string {
  return hash ? `${hash.slice(0, 12)}…` : '—'
}

function time(iso: string): string {
  return `${iso.slice(0, 10)} ${iso.slice(11, 16)}`
}

function rowClass({ row }: { row: BatchWindow }): string {
  return row.excursionReadings > 0 ? 'excursion-row' : ''
}

void load()
</script>

<template>
  <div class="iot">
    <h2>设备与上链</h2>
    <p class="muted">
      设备签名读数经 EMQX 进入 iot-ingest，Flink 按时间窗口切批，原文写对象存储，Merkle Root 上链。
      这里按窗口展示温度与上链状态，并可从原文重算根与链上比对。
    </p>

    <el-form
      inline
      @submit.prevent="load"
    >
      <el-form-item label="批次号">
        <el-input
          v-model="batchId"
          data-test="batch-id"
          style="width: 200px"
        />
      </el-form-item>
      <el-form-item>
        <el-button
          type="primary"
          native-type="submit"
          data-test="load"
          :loading="loading"
        >
          查询
        </el-button>
      </el-form-item>
    </el-form>

    <el-alert
      v-if="problem"
      data-test="problem"
      type="error"
      :closable="false"
      :title="describeProblem(problem)"
    />

    <template v-if="data">
      <el-empty
        v-if="!data.windows || data.windows.length === 0"
        data-test="empty"
        description="这个批次还没有已聚合的窗口"
      />
      <template v-else>
        <el-row
          :gutter="16"
          class="stats"
        >
          <el-col :span="6">
            <el-statistic
              title="窗口"
              :value="totals.windows"
            />
          </el-col>
          <el-col :span="6">
            <el-statistic
              title="读数"
              :value="totals.readings"
            />
          </el-col>
          <el-col :span="6">
            <el-statistic
              title="超温读数"
              :value="totals.excursions"
              data-test="excursions"
            />
          </el-col>
          <el-col :span="6">
            <el-statistic
              title="已上链窗口"
              :value="totals.anchored"
            />
          </el-col>
        </el-row>
        <p
          v-if="data.truncated"
          class="muted"
        >
          只显示前 {{ data.windows.length }} 个窗口。
        </p>

        <el-card
          shadow="never"
          class="card"
        >
          <template #header>
            温度（每个窗口的平均值与最低到最高范围；红点为有超温读数的窗口）
          </template>
          <TemperatureChart :windows="data.windows" />
        </el-card>

        <el-card
          shadow="never"
          class="card"
        >
          <template #header>
            批次窗口
          </template>
          <el-table
            :data="data.windows"
            size="small"
            highlight-current-row
            :row-class-name="rowClass"
            data-test="windows"
            @current-change="(row: BatchWindow | null) => { if (row) selected = row }"
          >
            <el-table-column
              label="窗口开始（UTC）"
              width="150"
            >
              <template #default="{ row }">
                {{ time(row.windowStart) }}
              </template>
            </el-table-column>
            <el-table-column
              prop="readings"
              label="读数"
              width="70"
            />
            <el-table-column
              prop="deviceCount"
              label="设备"
              width="60"
            />
            <el-table-column
              label="温度 °C（最低 / 平均 / 最高）"
              width="200"
            >
              <template #default="{ row }">
                {{ row.temperatureMin.toFixed(2) }} / {{ row.temperatureAvg.toFixed(2) }} / {{ row.temperatureMax.toFixed(2) }}
              </template>
            </el-table-column>
            <el-table-column
              prop="excursionReadings"
              label="超温"
              width="60"
            />
            <el-table-column
              label="Merkle Root"
              width="130"
            >
              <template #default="{ row }">
                <code :title="row.merkleRoot">{{ short(row.merkleRoot) }}</code>
              </template>
            </el-table-column>
            <el-table-column
              label="上链"
              width="120"
            >
              <template #default="{ row }">
                <el-tag
                  size="small"
                  :type="row.anchorStatus === 'SUCCEEDED' ? 'success' : 'warning'"
                >
                  {{ row.anchorStatus }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column
              label="校验原文"
              min-width="260"
            >
              <template #default="{ row }">
                <div class="verify">
                  <el-button
                    size="small"
                    data-test="verify"
                    :loading="verifying === row.anchorKey"
                    @click.stop="verify(row)"
                  >
                    校验原文
                  </el-button>
                  <template v-if="verifications[row.anchorKey]">
                    <el-tag
                      v-if="isVerification(verifications[row.anchorKey])"
                      data-test="verify-result"
                      :type="(verifications[row.anchorKey] as WindowVerification).status === 'MATCH' ? 'success' : 'danger'"
                      :title="`重算 ${(verifications[row.anchorKey] as WindowVerification).recomputedRoot ?? '—'}\n链上 ${(verifications[row.anchorKey] as WindowVerification).onChainRoot ?? '—'}`"
                    >
                      {{ STATUS_TEXT[(verifications[row.anchorKey] as WindowVerification).status] }}
                    </el-tag>
                    <span
                      v-else
                      class="error"
                      data-test="verify-problem"
                    >{{ describeProblem(verifications[row.anchorKey] as ApiProblem) }}</span>
                  </template>
                </div>
              </template>
            </el-table-column>
          </el-table>
        </el-card>

        <ChainTrail :keys="trailKeys" />
      </template>
    </template>
  </div>
</template>

<style scoped>
.muted { color: #909399; }
.stats { margin: 8px 0 16px; }
.card { margin-bottom: 16px; }
.verify { display: flex; align-items: center; gap: 8px; }
.error { color: #f56c6c; font-size: 12px; }
code { font-size: 12px; }
:deep(.excursion-row) { background: #fef0f0; }
</style>
