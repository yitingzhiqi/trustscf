<script setup lang="ts">
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { useApi, type Persona } from '../api/client'
import { ApiError, describeProblem, type ApiProblem } from '../api/problem'
import { financingAmount, newIdempotencyKey, scf, type PlaceOrder } from '../api/scf'
import ChainTrail from '../components/ChainTrail.vue'
import {
  chainKeys, confirmationExpired, currentStep, emptyFlow, loadFlow, outcomeUnknown, PERSONA_LABEL, personaOf, saveFlow,
  STEPS, stepIndex, type FlowState, type PendingRequest, type StepId,
} from '../financing/flow'
import { staticBackend } from '../static/mode'
import { useSessionStore } from '../stores/session'

const api = useApi()
const session = useSessionStore()

const flow = ref<FlowState>(loadFlow())
watch(flow, (value) => saveFlow(value), { deep: true })

const step = computed(() => currentStep(flow.value))
const info = computed(() => STEPS.find((s) => s.id === step.value) ?? null)
const myPersona = computed(() => personaOf(session.roles))
const wrongPersona = computed(() => info.value?.persona != null && info.value.persona !== myPersona.value)

const orderForm = reactive({ batchNo: 'BATCH-00000', sku: 'FRUIT-CHERRY-5KG', quantity: 1200, unitPrice: 86.5 })
const financeForm = reactive({ amount: 0 })
watch(() => flow.value.receivable?.amount, (amount) => {
  if (amount !== undefined) financeForm.amount = financingAmount(amount)
}, { immediate: true })

const busy = ref(false)
const problem = ref<ApiProblem | null>(null)
const replayNote = ref<string | null>(null)
const chain = ref<InstanceType<typeof ChainTrail> | null>(null)

/**
 * The pending request of a step, or a new one. While a request's outcome is unknown, its key and body are
 * resent unchanged, whatever the form shows now; otherwise a fresh key goes with the current parameters.
 */
function requestFor(id: StepId, body?: () => unknown): PendingRequest {
  const existing = flow.value.pending[id]
  if (existing) return existing
  const request: PendingRequest = { key: newIdempotencyKey(), body: body?.() }
  flow.value.pending[id] = request
  return request
}

/** Runs one command; keeps its request only when the outcome is unknown, so a retry replays it exactly. */
async function run(id: StepId, command: Command) {
  busy.value = true
  problem.value = null
  const request = requestFor(id, command.body)
  try {
    await command.send(request.key, request.body)
    delete flow.value.pending[id]
    void chain.value?.load()
  } catch (e) {
    const p: ApiProblem = e instanceof ApiError ? e.problem : { status: 0, title: String(e) }
    if (!outcomeUnknown(p.status)) delete flow.value.pending[id]
    problem.value = p
  } finally {
    busy.value = false
  }
}

async function switchTo(persona: Persona) {
  busy.value = true
  problem.value = null
  try {
    session.start(await api.login(persona))
    ElMessage.success(`已切换为${PERSONA_LABEL[persona]}`)
  } catch (e) {
    problem.value = e instanceof ApiError ? e.problem : { status: 0, title: String(e) }
  } finally {
    busy.value = false
  }
}

async function refreshFinancing() {
  const { receivable, financing } = flow.value
  if (!receivable || !financing) return
  flow.value.financing = await scf.getFinancing(api, receivable.id, financing.id)
  flow.value.receivable = await scf.getReceivable(api, receivable.id)
}

/** A command: how to build its parameters (once) and how to send them with a key. */
interface Command {
  body?: () => unknown
  send: (key: string, body: unknown) => Promise<void>
}

const actions: Partial<Record<StepId, Command>> = {
  place: {
    body: (): PlaceOrder => ({
      buyerId: session.callerId ?? '', supplierId: 'SUPPLIER-0001', sku: orderForm.sku,
      quantity: orderForm.quantity, unitPrice: orderForm.unitPrice, currency: 'CNY', paymentTermDays: 90,
      batchNo: orderForm.batchNo,
    }),
    send: async (key, body) => {
      flow.value.order = await scf.placeOrder(api, key, body as PlaceOrder)
      flow.value.placeKey = key
      flow.value.receivable = undefined
      flow.value.financing = undefined
      flow.value.confirmation = undefined
    },
  },
  ship: {
    send: async (key) => {
      flow.value.order = await scf.ship(api, key, flow.value.order!.id)
    },
  },
  receive: {
    body: () => flow.value.order!.quantity,
    send: async (key, quantity) => {
      const receipt = await scf.receive(api, key, flow.value.order!.id, quantity as number)
      flow.value.receivable = receipt.receivable
      flow.value.order = await scf.getOrder(api, flow.value.order!.id)
    },
  },
  confirm: {
    send: async (key) => {
      flow.value.receivable = await scf.confirmReceivable(api, key, flow.value.receivable!.id)
    },
  },
  apply: {
    body: () => financeForm.amount,
    send: async (key, amount) => {
      const receivable = flow.value.receivable!
      flow.value.financing = await scf.applyForFinancing(api, key, receivable.id, `APP-${receivable.id}`,
        amount as number)
      flow.value.confirmation = undefined
      flow.value.receivable = await scf.getReceivable(api, receivable.id)
    },
  },
  approve: {
    send: async (key) => {
      flow.value.financing = await scf.approve(api, key, flow.value.receivable!.id, flow.value.financing!.id)
    },
  },
  prepare: {
    send: async (key) => {
      flow.value.confirmation = await scf.prepareDisbursement(api, key, flow.value.receivable!.id,
        flow.value.financing!.id)
      await refreshFinancing()
    },
  },
  settle: {
    send: async (key) => {
      flow.value.financing = await scf.settle(api, key, flow.value.receivable!.id, flow.value.financing!.id)
      flow.value.receivable = await scf.getReceivable(api, flow.value.receivable!.id)
    },
  },
}

function act() {
  const command = actions[step.value]
  if (command) void run(step.value, command)
}

/**
 * The operator missed the confirmation's deadline: the funder prepares a new one (scf-core allows it only after
 * expiry), which the operator must confirm again. Nothing here confirms the payout itself.
 */
function prepareAgain() {
  void run('prepare', actions.prepare!)
}

const now = ref(Date.now())
const expired = computed(() => step.value === 'operator' && confirmationExpired(flow.value, now.value))
const clock = setInterval(() => { now.value = Date.now() }, 1000)
onUnmounted(() => clearInterval(clock))

async function refresh() {
  busy.value = true
  problem.value = null
  try {
    await refreshFinancing()
    void chain.value?.load()
  } catch (e) {
    problem.value = e instanceof ApiError ? e.problem : { status: 0, title: String(e) }
  } finally {
    busy.value = false
  }
}

/** Sends the order request again with the same Idempotency-Key: scf-core answers with the same order. */
async function replayOrder() {
  const { placeKey, order } = flow.value
  if (!placeKey || !order) return
  busy.value = true
  problem.value = null
  try {
    const again = await scf.placeOrder(api, placeKey, {
      buyerId: order.buyerId, supplierId: order.supplierId, sku: order.sku, quantity: order.quantity,
      unitPrice: order.unitPrice, currency: order.currency, paymentTermDays: order.paymentTermDays,
      batchNo: order.batchNo ?? '',
    })
    replayNote.value = again.id === order.id
      ? `同一幂等键重发：仍是 ${again.orderNo}，没有生成第二张订单`
      : `注意：重发得到了另一张订单 ${again.orderNo}`
  } catch (e) {
    problem.value = e instanceof ApiError ? e.problem : { status: 0, title: String(e) }
  } finally {
    busy.value = false
  }
}

function restart() {
  flow.value = emptyFlow()
  problem.value = null
  replayNote.value = null
}

/** Static demo (T607): plays the operator's recorded confirmation, which in the real system never runs in a browser. */
const replay = staticBackend()
async function playOperator() {
  replay?.confirmOperator()
  await refresh()
}

const operatorCommand = computed(() => {
  const { receivable, financing, confirmation } = flow.value
  if (!receivable || !financing || !confirmation) return ''
  return [
    '# 运维在内网（不经 gateway-edge）执行，令牌只在运维手里',
    `curl -X POST "$SCF_CORE_URL/api/scf/internal/receivables/${receivable.id}/financings/${financing.id}/disbursement-confirmation" \\`,
    '  -H "Authorization: Bearer $TRUSTSCF_SCF_FINANCING_OPERATOR_TOKEN" \\',
    `  -H "Idempotency-Key: $(uuidgen)" -H "Content-Type: application/json" \\`,
    `  -d '{"confirmationId":"${confirmation.id}"}'`,
  ].join('\n')
})

const keys = computed(() => chainKeys(flow.value))

// The financing may have moved on elsewhere (the risk agent page approves or rejects it): read it again on entry.
if (flow.value.financing) void refresh()
</script>

<template>
  <div class="financing">
    <div class="title-row">
      <h2>应收与融资</h2>
      <el-button
        data-test="restart"
        :disabled="busy"
        @click="restart"
      >
        重新开始
      </el-button>
    </div>

    <el-steps
      :active="stepIndex(step)"
      finish-status="success"
      align-center
      class="steps"
    >
      <el-step
        v-for="s in STEPS"
        :key="s.id"
        :title="s.title"
        :description="s.persona ? PERSONA_LABEL[s.persona] : '运维'"
      />
    </el-steps>

    <el-card
      shadow="never"
      class="action"
      data-test="action"
    >
      <template v-if="step === 'done'">
        <el-result
          icon="success"
          title="融资已结清"
          sub-title="订单、收货、确权、融资、放款、结清的每一次状态变化都已进入链上留痕"
        />
      </template>
      <template v-else-if="info">
        <div class="step-head">
          <strong data-test="step-title">{{ info.title }}</strong>
          <el-tag
            v-if="info.persona"
            :type="wrongPersona ? 'warning' : 'success'"
          >
            由{{ PERSONA_LABEL[info.persona] }}操作
          </el-tag>
        </div>
        <p class="muted">
          {{ info.description }}
        </p>
        <p
          v-if="step === 'approve'"
          class="muted"
          data-test="agent-hint"
        >
          也可以先到「风控 Agent」页请 Agent 评估，资金方确认后由 risk-agent 审批；回到本页会重新读取融资状态。
        </p>

        <el-form
          v-if="step === 'place'"
          inline
          :disabled="flow.pending.place !== undefined"
        >
          <el-form-item label="批次号">
            <el-input
              v-model="orderForm.batchNo"
              style="width: 150px"
            />
          </el-form-item>
          <el-form-item label="数量（箱）">
            <el-input-number
              v-model="orderForm.quantity"
              :min="1"
            />
          </el-form-item>
          <el-form-item label="单价（CNY）">
            <el-input-number
              v-model="orderForm.unitPrice"
              :min="0.01"
              :precision="2"
              :step="0.5"
            />
          </el-form-item>
        </el-form>

        <el-form
          v-if="step === 'apply'"
          inline
          :disabled="flow.pending.apply !== undefined"
        >
          <el-form-item label="融资金额（CNY）">
            <el-input-number
              v-model="financeForm.amount"
              data-test="finance-amount"
              :min="0.01"
              :precision="2"
            />
          </el-form-item>
          <span class="muted">默认应收金额的 80%</span>
        </el-form>

        <template v-if="step === 'operator'">
          <el-alert
            type="info"
            :closable="false"
            show-icon
            title="放款是高风险操作，需要第二个人复核"
            data-test="operator-note"
          >
            <p>
              放款确认单 <code>{{ flow.confirmation?.id ?? '—' }}</code>，
              有效期到 {{ flow.confirmation?.expiresAt ?? '—' }}。网关拒绝转发 <code>/internal/</code> 路径，
              浏览器里的任何角色都不能完成这一步；运维核对后在内网执行：
            </p>
          </el-alert>
          <el-alert
            v-if="expired"
            type="warning"
            :closable="false"
            show-icon
            data-test="expired"
            title="这张放款确认单已过期，运维无法再用它确认；资金方可重新发起，再交运维复核"
          />
          <pre
            v-else
            data-test="operator-command"
          >{{ operatorCommand }}</pre>
          <div class="buttons">
            <el-button
              type="primary"
              data-test="refresh"
              :loading="busy"
              @click="refresh"
            >
              刷新融资状态
            </el-button>
            <el-button
              v-if="replay && !expired"
              data-test="static-operator"
              :disabled="busy"
              @click="playOperator"
            >
              模拟运维确认（静态演示）
            </el-button>
            <template v-if="expired">
              <el-button
                v-if="myPersona !== 'FUNDER'"
                data-test="switch-funder"
                :disabled="busy"
                @click="switchTo('FUNDER')"
              >
                切换为资金方
              </el-button>
              <el-button
                v-else
                type="warning"
                data-test="prepare-again"
                :loading="busy"
                @click="prepareAgain"
              >
                重新发起放款确认
              </el-button>
            </template>
          </div>
        </template>

        <div
          v-else
          class="buttons"
        >
          <template v-if="wrongPersona && info.persona">
            <el-button
              type="primary"
              data-test="switch"
              :loading="busy"
              @click="switchTo(info.persona)"
            >
              切换为{{ PERSONA_LABEL[info.persona] }}
            </el-button>
            <el-button
              link
              data-test="try-anyway"
              :disabled="busy"
              @click="act"
            >
              仍以当前身份（{{ myPersona ? PERSONA_LABEL[myPersona] : '无' }}）尝试
            </el-button>
          </template>
          <el-button
            v-else
            type="primary"
            data-test="act"
            :loading="busy"
            @click="act"
          >
            {{ info.title }}
          </el-button>
          <span
            v-if="flow.pending[step]"
            class="muted"
            data-test="pending-note"
          >上次结果未知，重试会原样重发同一请求（同一幂等键、同样参数）</span>
        </div>
      </template>

      <el-alert
        v-if="problem"
        class="problem"
        data-test="problem"
        type="error"
        :closable="false"
        :title="describeProblem(problem)"
      />
    </el-card>

    <el-row :gutter="16">
      <el-col :span="12">
        <el-card
          shadow="never"
          data-test="records"
        >
          <template #header>
            业务单据（scf-core）
          </template>
          <el-descriptions
            :column="1"
            border
            size="small"
          >
            <el-descriptions-item label="订单">
              <template v-if="flow.order">
                {{ flow.order.orderNo }} · {{ flow.order.quantity }} 箱 × {{ flow.order.unitPrice }}
                · 批次 {{ flow.order.batchNo ?? '—' }} · <el-tag size="small">
                  {{ flow.order.status }}
                </el-tag>
                <el-button
                  v-if="flow.placeKey"
                  link
                  size="small"
                  data-test="replay"
                  :disabled="busy"
                  @click="replayOrder"
                >
                  同一幂等键重发
                </el-button>
              </template>
              <span v-else>—</span>
            </el-descriptions-item>
            <el-descriptions-item label="应收账款">
              <template v-if="flow.receivable">
                {{ flow.receivable.receivableNo }} · {{ flow.receivable.amount }} {{ flow.receivable.currency }}
                · 到期 {{ flow.receivable.dueDate }} · <el-tag size="small">
                  {{ flow.receivable.status }}
                </el-tag>
              </template>
              <span v-else>—</span>
            </el-descriptions-item>
            <el-descriptions-item label="融资">
              <template v-if="flow.financing">
                {{ flow.financing.financingNo }} · {{ flow.financing.amount }}
                · <el-tag size="small">
                  {{ flow.financing.status }}
                </el-tag>
              </template>
              <span v-else>—</span>
            </el-descriptions-item>
          </el-descriptions>
          <p
            v-if="replayNote"
            class="replay"
            data-test="replay-note"
          >
            {{ replayNote }}
          </p>
        </el-card>
      </el-col>
      <el-col :span="12">
        <ChainTrail
          ref="chain"
          :keys="keys"
        />
      </el-col>
    </el-row>
  </div>
</template>

<style scoped>
.title-row { display: flex; justify-content: space-between; align-items: center; }
.steps { margin: 16px 0 24px; }
.action { margin-bottom: 16px; }
.step-head { display: flex; align-items: center; gap: 12px; }
.buttons { display: flex; align-items: center; gap: 12px; }
.muted { color: #909399; }
.problem { margin-top: 12px; }
.replay { color: #67c23a; margin: 8px 0 0; }
pre { background: #f5f7fa; padding: 12px; overflow: auto; font-size: 12px; }
code { font-size: 12px; background: #f5f7fa; padding: 1px 4px; }
</style>
