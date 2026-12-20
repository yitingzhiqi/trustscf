<script setup lang="ts">
import { computed, ref } from 'vue'
import { useApi } from '../api/client'
import { ApiError, describeProblem, type ApiProblem } from '../api/problem'
import {
  buildMatrix, DISCREPANCY_TEXT, DOC_TYPE_TEXT, DOC_TYPES, flaggedDocuments, missingCells, PARTY_TEXT, reconcile,
  signedAmount, VERDICT_TEXT, type Arbitration, type Discrepancy, type DocType, type MatrixRow, type ReconDocument,
  type ReconRun,
} from '../api/reconcile'
import ChainTrail from '../components/ChainTrail.vue'

const api = useApi()

const batchNo = ref('BATCH-00000')
const loadedBatch = ref<string | null>(null)
const documents = ref<ReconDocument[]>([])
const run = ref<ReconRun | null>(null)
const loading = ref(false)
const running = ref(false)
const problem = ref<ApiProblem | null>(null)
const selected = ref<Discrepancy | null>(null)

/** Arbitration answers by discrepancy id, so each finding keeps its last verdict. */
const arbitrations = ref<Record<number, Arbitration | ApiProblem>>({})
const arbitrating = ref<number | null>(null)

const rows = computed(() => buildMatrix(documents.value))
const flagged = computed(() => flaggedDocuments(run.value))
const missing = computed(() => missingCells(run.value, rows.value))
const selectedIds = computed(() => new Set(selected.value?.documents.map((d) => d.id) ?? []))

/** True when documents arrived after the run, so the findings may be out of date. */
const stale = computed(() => run.value !== null && run.value.documentCount !== documents.value.length)

const trailKeys = computed(() => {
  if (!selected.value) return []
  const byId = new Map(documents.value.map((d) => [d.id, d]))
  const keys = new Map<string, string>()
  for (const ref of selected.value.documents) {
    const doc = byId.get(ref.id)
    if (doc) keys.set(doc.businessKey, `${DOC_TYPE_TEXT[doc.docType]} ${doc.docNo}`)
  }
  return [...keys].map(([key, label]) => ({ key, label }))
})

function asProblem(e: unknown): ApiProblem {
  return e instanceof ApiError ? e.problem : { status: 0, title: String(e) }
}

/**
 * Bumped by every query. An answer that comes back after the page moved on (another batch, or the same
 * batch queried again) belongs to a view that is gone, so it is dropped instead of overwriting this one.
 */
let view = 0

async function load() {
  const v = ++view
  loading.value = true
  running.value = false
  arbitrating.value = null
  problem.value = null
  selected.value = null
  arbitrations.value = {}
  const batch = batchNo.value.trim()
  try {
    const [docs, latest] = await Promise.all([reconcile.documents(api, batch), reconcile.latestRun(api, batch)])
    if (v !== view) return
    documents.value = docs
    run.value = latest
    loadedBatch.value = batch
  } catch (e) {
    if (v !== view) return
    documents.value = []
    run.value = null
    loadedBatch.value = null
    problem.value = asProblem(e)
  } finally {
    if (v === view) loading.value = false
  }
}

async function reconcileNow() {
  // While a query is pending, the batch shown is about to be replaced: a rerun now would belong to neither.
  if (loading.value || !loadedBatch.value) return
  const v = view
  running.value = true
  problem.value = null
  const batch = loadedBatch.value!
  try {
    // The run covers every document the server holds now, so reload them too; documents arriving
    // between the two calls show up as the stale warning rather than being silently missed.
    const latest = await reconcile.run(api, batch)
    const docs = await reconcile.documents(api, batch)
    if (v !== view) return
    documents.value = docs
    run.value = latest
    selected.value = null
    arbitrations.value = {}
  } catch (e) {
    if (v === view) problem.value = asProblem(e)
  } finally {
    if (v === view) running.value = false
  }
}

async function arbitrate(d: Discrepancy) {
  const v = view
  arbitrating.value = d.id
  try {
    const result = await reconcile.arbitrate(api, d.id)
    if (v === view) arbitrations.value[d.id] = result
  } catch (e) {
    if (v === view) arbitrations.value[d.id] = asProblem(e)
  } finally {
    if (v === view) arbitrating.value = null
  }
}

function isArbitration(value: Arbitration | ApiProblem | undefined): value is Arbitration {
  return value !== undefined && 'verdict' in value
}

function cellClass(row: MatrixRow, type: DocType): string[] {
  const docs = row.cells[type]
  const classes: string[] = []
  if (docs.some((d) => flagged.value.has(d.id))) classes.push('flagged')
  if (docs.some((d) => selectedIds.value.has(d.id))) classes.push('selected')
  if (row.orderNo && missing.value.has(`${row.orderNo}|${type}`)) classes.push('missing')
  return classes
}

function findingsOf(doc: ReconDocument): string {
  return (flagged.value.get(doc.id) ?? []).map((t) => DISCREPANCY_TEXT[t]).join('；')
}

function money(amount: string | null, currency: string | null): string {
  if (amount === null) return ''
  return `${Number(amount).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })} ${currency ?? ''}`
}

function diffText(d: Discrepancy): string {
  const parts: string[] = []
  if (d.quantityDiff !== null) parts.push(`数量 ${d.quantityDiff > 0 ? '+' : ''}${d.quantityDiff}`)
  if (d.amountDiff !== null) parts.push(`金额 ${signedAmount(d.amountDiff, d.currency)}`)
  return parts.join('，') || '—'
}

function short(hash: string | null): string {
  return hash ? `${hash.slice(0, 12)}…` : '—'
}

function select(row: Discrepancy | null) {
  selected.value = row
}

void load()
</script>

<template>
  <div class="reconcile">
    <h2>四方对账</h2>
    <p class="muted">
      订单、收货单由 scf-core 发事件自动进入 reconcile，发票（卖方）与付款（买方）由来源方先上链再推送。
      对账按订单号、发票号把四类单据连起来比对数量与金额；有争议时用链上哈希裁定是谁改了单据。
    </p>

    <el-form
      inline
      @submit.prevent="load"
    >
      <el-form-item label="批次号">
        <el-input
          v-model="batchNo"
          data-test="batch-no"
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
        <el-button
          data-test="run"
          :disabled="loading || !loadedBatch || documents.length === 0"
          :loading="running"
          @click="reconcileNow"
        >
          重新对账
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

    <template v-if="loadedBatch">
      <el-empty
        v-if="documents.length === 0"
        data-test="empty"
        description="这个批次还没有单据"
      />
      <template v-else>
        <el-row
          :gutter="16"
          class="stats"
        >
          <el-col :span="6">
            <el-statistic
              title="单据（含版本）"
              :value="documents.length"
            />
          </el-col>
          <el-col :span="6">
            <el-statistic
              title="订单"
              :value="rows.filter((r) => r.orderNo !== null).length"
            />
          </el-col>
          <el-col :span="6">
            <el-statistic
              title="差异"
              :value="run?.discrepancyCount ?? 0"
              data-test="discrepancy-count"
            />
          </el-col>
          <el-col :span="6">
            <div class="run-info">
              <div class="muted">
                最近一次对账
              </div>
              <div v-if="run">
                #{{ run.runId }} · {{ run.createdAt.slice(0, 16).replace('T', ' ') }}
                <el-tag
                  v-if="run.replayed"
                  size="small"
                  type="info"
                  data-test="replayed"
                >
                  输入未变，返回已有结果
                </el-tag>
              </div>
              <div
                v-else
                data-test="no-run"
              >
                还没对过账
              </div>
            </div>
          </el-col>
        </el-row>

        <el-alert
          v-if="stale"
          data-test="stale"
          type="warning"
          :closable="false"
          title="最近一次对账之后又收到了单据，点「重新对账」看最新结果"
        />

        <el-card
          shadow="never"
          class="card"
        >
          <template #header>
            四类单据对照（红色：涉及差异；虚线：应有而没有；蓝框：当前选中的差异）
          </template>
          <table
            class="matrix"
            data-test="matrix"
          >
            <thead>
              <tr>
                <th>订单号</th>
                <th
                  v-for="t in DOC_TYPES"
                  :key="t"
                >
                  {{ DOC_TYPE_TEXT[t] }}
                </th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="row in rows"
                :key="row.orderNo ?? '(orphans)'"
              >
                <th>{{ row.orderNo ?? '未关联' }}</th>
                <td
                  v-for="t in DOC_TYPES"
                  :key="t"
                  :class="cellClass(row, t)"
                  :data-test="`cell-${row.orderNo ?? 'orphans'}-${t}`"
                >
                  <div
                    v-for="doc in row.cells[t]"
                    :key="doc.id"
                    class="doc"
                    :title="findingsOf(doc) || '无差异'"
                  >
                    <div class="doc-no">
                      {{ doc.docNo }}
                      <span class="muted">{{ PARTY_TEXT[doc.sourceParty] }}</span>
                    </div>
                    <div>
                      <span v-if="doc.quantity !== null">{{ doc.quantity }} 件</span>
                      <span v-if="doc.amount !== null"> · {{ money(doc.amount, doc.currency) }}</span>
                    </div>
                    <code :title="doc.contentHash">{{ short(doc.contentHash) }}</code>
                  </div>
                  <span
                    v-if="row.cells[t].length === 0"
                    class="muted"
                  >—</span>
                </td>
              </tr>
            </tbody>
          </table>
        </el-card>

        <el-card
          shadow="never"
          class="card"
        >
          <template #header>
            差异与链上仲裁
          </template>
          <el-empty
            v-if="!run || run.discrepancies.length === 0"
            data-test="no-discrepancy"
            :description="run ? '四类单据全部对上，没有差异' : '还没对过账'"
            :image-size="60"
          />
          <el-table
            v-else
            :data="run.discrepancies"
            size="small"
            highlight-current-row
            data-test="discrepancies"
            @current-change="select"
          >
            <el-table-column
              prop="seq"
              label="#"
              width="50"
            />
            <el-table-column
              label="差异"
              width="200"
            >
              <template #default="{ row }">
                <div>{{ DISCREPANCY_TEXT[row.type as Discrepancy['type']] }}</div>
                <code class="muted">{{ row.type }}</code>
              </template>
            </el-table-column>
            <el-table-column
              label="订单 / 发票"
              width="200"
            >
              <template #default="{ row }">
                <div>{{ row.orderNo ?? '—' }}</div>
                <div class="muted">
                  {{ row.invoiceNo ?? '' }}
                </div>
              </template>
            </el-table-column>
            <el-table-column
              label="差额"
              width="190"
            >
              <template #default="{ row }">
                {{ diffText(row) }}
              </template>
            </el-table-column>
            <el-table-column
              label="涉及单据"
              width="200"
            >
              <template #default="{ row }">
                <div
                  v-for="d in (row as Discrepancy).documents"
                  :key="d.id"
                >
                  {{ DOC_TYPE_TEXT[d.docType] }} {{ d.docNo }}（{{ PARTY_TEXT[d.sourceParty] }}）
                </div>
              </template>
            </el-table-column>
            <el-table-column
              label="链上仲裁"
              min-width="280"
            >
              <template #default="{ row }">
                <el-button
                  size="small"
                  data-test="arbitrate"
                  :loading="arbitrating === row.id"
                  @click.stop="arbitrate(row)"
                >
                  拿链上哈希裁定
                </el-button>
                <template v-if="arbitrations[row.id]">
                  <div
                    v-if="isArbitration(arbitrations[row.id])"
                    class="verdict"
                    data-test="verdict"
                  >
                    <el-tag
                      :type="(arbitrations[row.id] as Arbitration).verdict === 'TAMPERED' ? 'danger'
                        : (arbitrations[row.id] as Arbitration).verdict === 'AUTHENTIC' ? 'success' : 'warning'"
                    >
                      {{ VERDICT_TEXT[(arbitrations[row.id] as Arbitration).verdict] }}
                    </el-tag>
                    <div
                      v-for="c in (arbitrations[row.id] as Arbitration).documents"
                      :key="c.document.id"
                      class="checked"
                      data-test="checked"
                      :title="`重算 ${c.recomputedHash}\n链上 ${c.onChainHash ?? '—'}`"
                    >
                      {{ DOC_TYPE_TEXT[c.document.docType] }} {{ c.document.docNo }} #{{ c.document.id }}：
                      <span :class="c.status === 'MATCH' ? 'ok' : 'error'">{{ c.status }}</span>
                    </div>
                  </div>
                  <div
                    v-else
                    class="error"
                    data-test="arbitrate-problem"
                  >
                    {{ describeProblem(arbitrations[row.id] as ApiProblem) }}
                  </div>
                </template>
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
.card { margin: 16px 0; }
.run-info { font-size: 13px; line-height: 1.8; }
.matrix { width: 100%; border-collapse: collapse; font-size: 12px; }
.matrix th, .matrix td { border: 1px solid #ebeef5; padding: 6px 8px; text-align: left; vertical-align: top; }
.matrix thead th { background: #f5f7fa; }
.matrix tbody th { white-space: nowrap; font-weight: normal; }
.matrix td.flagged { background: #fef0f0; }
.matrix td.missing { outline: 2px dashed #f56c6c; outline-offset: -3px; }
.matrix td.selected { box-shadow: inset 0 0 0 2px #409eff; }
.doc + .doc { margin-top: 6px; padding-top: 6px; border-top: 1px dotted #dcdfe6; }
.doc-no { font-weight: 600; }
.verdict { margin-top: 6px; }
.checked { font-size: 12px; }
.ok { color: #67c23a; }
.error { color: #f56c6c; font-size: 12px; }
code { font-size: 11px; }
</style>
