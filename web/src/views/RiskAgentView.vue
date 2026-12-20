<script setup lang="ts">
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import { useApi } from '../api/client'
import { ApiError, describeProblem, type ApiProblem } from '../api/problem'
import {
  canDecide, DECISION_ERROR_TEXT, DOWNGRADE_TEXT, expired, flaggedSteps, loadRiskState, reasonRequired,
  RECOMMENDATION_TEXT, riskAgent, RISK_TEXT, saveRiskState, SIGNAL_TEXT, STATUS_TEXT, stepsByTurn,
  type Decision, type Proposal, type Run, type RunVerification,
} from '../api/riskAgent'
import { newIdempotencyKey } from '../api/scf'
import { loadFlow, outcomeUnknown, personaOf } from '../financing/flow'
import { useSessionStore } from '../stores/session'

const api = useApi()
const session = useSessionStore()
const isFunder = computed(() => personaOf(session.roles) === 'FUNDER')

const state = ref(loadRiskState())
watch(state, (value) => saveRiskState(value), { deep: true })

// Prefilled from this tab's financing flow when it waits for approval.
const flow = loadFlow()
const form = reactive({
  receivableId: state.value.pendingReview?.receivableId ?? flow.receivable?.id ?? '',
  financingId: state.value.pendingReview?.financingId
    ?? (flow.financing?.status === 'REQUESTED' ? flow.financing.id : ''),
  question: state.value.pendingQuestion?.question ?? '冷链补充制度对超温批次的融资有什么要求？',
})

const proposal = ref<Proposal | null>(null)
const run = ref<Run | null>(null)
const verification = ref<RunVerification | null>(null)
const problem = ref<ApiProblem | null>(null)
const busy = ref<'review' | 'ask' | 'decide' | 'verify' | 'load' | null>(null)
const reason = ref('')

// Each new review or question bumps the generation; answers to an older one are dropped when they arrive.
let generation = 0

const now = ref(Date.now())
const clock = setInterval(() => { now.value = Date.now() }, 1000)
onUnmounted(() => clearInterval(clock))
const startedAt = ref(0)
const elapsed = computed(() => (busy.value === 'review' || busy.value === 'ask')
  ? Math.max(0, Math.round((now.value - startedAt.value) / 1000)) : 0)

function fail(e: unknown) {
  problem.value = e instanceof ApiError ? e.problem : { status: 0, title: String(e) }
}

const problemText = computed(() => {
  const p = problem.value
  if (!p) return ''
  const hint = p.code ? DECISION_ERROR_TEXT[p.code] : undefined
  return hint ? `${hint}（${describeProblem(p)}）` : describeProblem(p)
})

/** Reads the run behind a proposal or question; a late answer for a run the page left is dropped. */
async function loadRun(id: string, gen: number) {
  try {
    const loaded = await riskAgent.run(api, id)
    if (gen === generation) run.value = loaded
  } catch (e) {
    if (gen === generation) fail(e)
  }
}

async function review() {
  const gen = ++generation
  busy.value = 'review'
  startedAt.value = Date.now()
  problem.value = null
  verification.value = null
  const pending = state.value.pendingReview
    && state.value.pendingReview.receivableId === form.receivableId
    && state.value.pendingReview.financingId === form.financingId
    ? state.value.pendingReview
    : { key: newIdempotencyKey(), receivableId: form.receivableId, financingId: form.financingId }
  state.value.pendingReview = pending
  try {
    const result = await riskAgent.review(api, pending.key, pending.receivableId, pending.financingId)
    state.value.pendingReview = undefined
    if (gen !== generation) return
    proposal.value = result
    run.value = null
    reason.value = ''
    state.value.proposalId = result.id
    state.value.runId = result.runId
    await loadRun(result.runId, gen)
  } catch (e) {
    if (!(e instanceof ApiError) || !outcomeUnknown(e.problem.status)) state.value.pendingReview = undefined
    if (gen === generation) fail(e)
  } finally {
    if (gen === generation) busy.value = null
  }
}

async function ask() {
  const gen = ++generation
  busy.value = 'ask'
  startedAt.value = Date.now()
  problem.value = null
  verification.value = null
  const question = form.question.trim()
  const pending = state.value.pendingQuestion?.question === question
    ? state.value.pendingQuestion
    : { key: newIdempotencyKey(), question }
  state.value.pendingQuestion = pending
  try {
    const result = await riskAgent.ask(api, pending.key, pending.question)
    state.value.pendingQuestion = undefined
    if (gen !== generation) return
    proposal.value = null
    run.value = result
    state.value.proposalId = undefined
    state.value.runId = result.runId
  } catch (e) {
    // Outcome unknown, or still running under its lease: the same key picks the run up again.
    const keep = e instanceof ApiError
      && (outcomeUnknown(e.problem.status) || e.problem.code === 'RISK_AGENT.RUN_IN_PROGRESS')
    if (!keep) state.value.pendingQuestion = undefined
    if (gen === generation) fail(e)
  } finally {
    if (gen === generation) busy.value = null
  }
}

// A proposal read back while DECIDING shows the reason it was decided with.
watch(proposal, (p) => {
  if (p?.status === 'DECIDING' && p.decisionReason) reason.value = p.decisionReason
})

const needsReason = computed(() => (d: Decision) => proposal.value !== null
  && reasonRequired(proposal.value.recommendation, d))

/**
 * The only way to approve or reject from this page: a person confirms in a dialog, then risk-agent re-reads the
 * financing and calls scf-core as that person. Closing the dialog sends nothing.
 */
async function decide(decision: Decision) {
  const current = proposal.value
  if (!current || !canDecide(current, decision, Date.now())) return
  // A DECIDING proposal retries the decision already recorded, with its stored reason (risk-agent ignores a new one).
  const retry = current.status === 'DECIDING'
  const text = retry ? (current.decisionReason ?? '') : reason.value.trim()
  if (!retry && reasonRequired(current.recommendation, decision) && text.length === 0) {
    problem.value = { status: 0, title: '与建议不同或建议为转人工时必须写理由' }
    return
  }
  const verb = decision === 'APPROVE' ? '批准' : '拒绝'
  try {
    await ElMessageBox.confirm(
      `确认${verb}融资 ${current.financingId}？Agent ${RECOMMENDATION_TEXT[current.recommendation]}。确认后由 risk-agent 以你的身份调 scf-core 执行。`,
      `资金方确认：${verb}`,
      { confirmButtonText: `确认${verb}`, cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  const gen = generation
  busy.value = 'decide'
  problem.value = null
  try {
    const decided = await riskAgent.decide(api, current.id, decision, text || undefined)
    if (gen === generation) proposal.value = decided
  } catch (e) {
    if (gen !== generation) return
    fail(e)
    // Show what the proposal became (STALE, EXPIRED, back to PENDING after a 403 ...).
    try {
      const fresh = await riskAgent.proposal(api, current.id)
      if (gen === generation) proposal.value = fresh
    } catch {
      // Keep the first error on screen.
    }
  } finally {
    if (gen === generation) busy.value = null
  }
}

async function verify() {
  const id = run.value?.runId
  if (!id) return
  const gen = generation
  busy.value = 'verify'
  problem.value = null
  try {
    const result = await riskAgent.verify(api, id)
    if (gen === generation) verification.value = result
  } catch (e) {
    if (gen === generation) fail(e)
  } finally {
    if (gen === generation) busy.value = null
  }
}

/** After a reload: read the last proposal (or question run) of this tab again. */
async function restore() {
  const { proposalId, runId } = state.value
  if (!isFunder.value || (!proposalId && !runId)) return
  const gen = ++generation
  busy.value = 'load'
  try {
    if (proposalId) {
      const loaded = await riskAgent.proposal(api, proposalId)
      if (gen !== generation) return
      proposal.value = loaded
      await loadRun(loaded.runId, gen)
    } else if (runId) {
      await loadRun(runId, gen)
    }
  } catch (e) {
    if (gen === generation) fail(e)
  } finally {
    if (gen === generation) busy.value = null
  }
}
void restore()

const turns = computed(() => stepsByTurn(run.value?.steps ?? []))
const flagged = computed(() => flaggedSteps(run.value?.steps ?? []))
const proposalExpired = computed(() => proposal.value !== null && proposal.value.status === 'PENDING'
  && expired(proposal.value, now.value))
const recommendationType = (r: string) => (r === 'APPROVE' ? 'success' : r === 'REJECT' ? 'danger' : 'warning')

/**
 * intact needs both: the summary recomputed from the stored record equals the stored one, and the chain holds it.
 * A run anchors asynchronously, so a matching summary that is not on chain yet is a wait, not a failure.
 */
const verdict = computed(() => {
  const v = verification.value
  if (!v) return null
  const short = (h: string | null) => (h ? `${h.slice(0, 12)}…` : '无')
  if (v.intact) return { type: 'success' as const, text: `运行记录完整：重算摘要与库里一致，链上 ${v.ledgerStatus}` }
  if (v.ledgerStatus === 'NOT_ANCHORED' && v.storedSha256 === v.recomputedSha256) {
    return { type: 'info' as const, text: '摘要与库里一致，但还没有上链（运行摘要异步存证，几秒后再核验）' }
  }
  return {
    type: 'error' as const,
    text: `核验失败：库里摘要 ${short(v.storedSha256)}，按库里记录重算 ${short(v.recomputedSha256)}，链上 ${v.ledgerStatus}`,
  }
})

function signalText(name: string): string {
  return SIGNAL_TEXT[name] ?? name
}
</script>

<template>
  <div class="risk">
    <h2>风控 Agent</h2>
    <el-alert
      v-if="!isFunder"
      type="warning"
      :closable="false"
      data-test="not-funder"
      title="风控 Agent 只对资金方开放：请退出后用「资金方」登录"
    />

    <el-card
      shadow="never"
      class="block"
    >
      <template #header>
        评估一笔待审批的融资
      </template>
      <el-form
        inline
        :disabled="!isFunder || busy !== null"
        @submit.prevent="review"
      >
        <el-form-item label="应收号">
          <el-input
            v-model="form.receivableId"
            data-test="receivable-id"
            style="width: 200px"
          />
        </el-form-item>
        <el-form-item label="融资号">
          <el-input
            v-model="form.financingId"
            data-test="financing-id"
            style="width: 200px"
          />
        </el-form-item>
        <el-form-item>
          <el-button
            type="primary"
            native-type="submit"
            data-test="review"
            :loading="busy === 'review'"
            :disabled="!isFunder || busy !== null || !form.receivableId || !form.financingId"
          >
            请 Agent 评估
          </el-button>
        </el-form-item>
      </el-form>
      <el-form
        :disabled="!isFunder || busy !== null"
        @submit.prevent="ask"
      >
        <el-form-item label="或自由提问">
          <el-input
            v-model="form.question"
            data-test="question"
            maxlength="2000"
          >
            <template #append>
              <el-button
                native-type="submit"
                data-test="ask"
                :loading="busy === 'ask'"
                :disabled="!isFunder || busy !== null || form.question.trim().length === 0"
              >
                提问
              </el-button>
            </template>
          </el-input>
        </el-form-item>
      </el-form>
      <p
        v-if="busy === 'review' || busy === 'ask'"
        class="muted"
        data-test="waiting"
      >
        Agent 正在调用只读工具查数据……已等待 {{ elapsed }} 秒（一次评估通常要数十秒）
      </p>
      <el-alert
        v-if="problem"
        data-test="problem"
        type="error"
        :closable="false"
        :title="problemText"
      />
    </el-card>

    <el-card
      v-if="proposal"
      shadow="never"
      class="block"
      data-test="proposal"
    >
      <template #header>
        <div class="head">
          <span>建议 #{{ proposal.id }} · 融资 {{ proposal.financingId }}</span>
          <el-tag
            data-test="proposal-status"
            :type="proposal.status === 'CONFIRMED' ? 'success' : proposal.status === 'PENDING' ? 'info' : 'warning'"
          >
            {{ proposalExpired ? '已过期' : STATUS_TEXT[proposal.status] }}
          </el-tag>
        </div>
      </template>
      <div class="advice">
        <el-tag
          size="large"
          data-test="recommendation"
          :type="recommendationType(proposal.recommendation)"
        >
          {{ RECOMMENDATION_TEXT[proposal.recommendation] }}
        </el-tag>
        <el-tag
          v-if="proposal.advice.riskLevel"
          effect="plain"
        >
          {{ RISK_TEXT[proposal.advice.riskLevel] }}
        </el-tag>
        <span class="muted">评估时融资 {{ proposal.financingAtReview.status }} · {{ proposal.financingAtReview.amount }} 元 · 建议 {{ proposal.expiresAt }} 前有效</span>
      </div>
      <el-alert
        v-if="proposal.advice.downgrade"
        type="warning"
        :closable="false"
        data-test="downgrade"
        :title="`已降为转人工：${DOWNGRADE_TEXT[proposal.advice.downgrade]}`"
      />
      <p
        v-if="proposal.advice.summary"
        data-test="summary"
      >
        {{ proposal.advice.summary }}
      </p>
      <ol
        v-if="proposal.advice.reasons.length"
        data-test="reasons"
      >
        <li
          v-for="(r, i) in proposal.advice.reasons"
          :key="i"
        >
          {{ r }}
        </li>
      </ol>
      <el-table
        v-if="proposal.advice.evidence.length"
        :data="proposal.advice.evidence"
        size="small"
        data-test="evidence"
      >
        <el-table-column
          prop="tool"
          label="工具"
          width="190"
        />
        <el-table-column
          prop="field"
          label="字段"
          width="180"
        />
        <el-table-column
          prop="value"
          label="值"
        />
        <el-table-column
          label="核实"
          width="110"
        >
          <template #default="{ row }">
            <el-tag
              size="small"
              :type="row.verified ? 'success' : 'danger'"
            >
              {{ row.verified ? '已核实' : '未找到' }}
            </el-tag>
          </template>
        </el-table-column>
      </el-table>

      <div
        class="decide"
        data-test="decide"
      >
        <template v-if="proposal.status === 'PENDING' || proposal.status === 'DECIDING'">
          <el-input
            v-model="reason"
            data-test="reason"
            maxlength="500"
            :disabled="proposal.status !== 'PENDING' || proposalExpired"
            :placeholder="needsReason('APPROVE') && needsReason('REJECT') ? '转人工的建议，批准或拒绝都要写理由'
              : `与建议不同时必须写理由`"
          />
          <el-button
            type="success"
            data-test="approve"
            :loading="busy === 'decide'"
            :disabled="!isFunder || busy !== null || !canDecide(proposal, 'APPROVE', now)"
            @click="decide('APPROVE')"
          >
            {{ proposal.status === 'DECIDING' ? '重试批准' : '确认批准' }}
          </el-button>
          <el-button
            type="danger"
            data-test="reject"
            :loading="busy === 'decide'"
            :disabled="!isFunder || busy !== null || !canDecide(proposal, 'REJECT', now)"
            @click="decide('REJECT')"
          >
            {{ proposal.status === 'DECIDING' ? '重试拒绝' : '确认拒绝' }}
          </el-button>
        </template>
        <p
          v-if="proposalExpired || proposal.status === 'STALE' || proposal.status === 'EXPIRED'"
          class="muted"
          data-test="review-again"
        >
          这条建议已不能确认，请重新评估。
        </p>
        <p
          v-if="proposal.status === 'CONFIRMED'"
          data-test="decided"
        >
          {{ proposal.decidedBy }} 于 {{ proposal.decidedAt }} 确认{{ proposal.decision === 'APPROVE' ? '批准' : '拒绝' }}，
          scf-core 中融资现为 <strong>{{ proposal.financingStatusAfterDecision }}</strong>
          <span v-if="proposal.overridesAdvice">（与 Agent 建议不同，理由：{{ proposal.decisionReason }}）</span>
        </p>
        <p class="muted">
          Agent 只给建议；批准与拒绝只有资金方点按钮并在弹窗里再次确认后才执行，放款仍走「应收与融资」页的两步确认。
        </p>
      </div>
    </el-card>

    <el-card
      v-if="run"
      shadow="never"
      class="block"
      data-test="run"
    >
      <template #header>
        <div class="head">
          <span>工具调用日志（运行 {{ run.runId }}）</span>
          <el-button
            size="small"
            data-test="verify"
            :loading="busy === 'verify'"
            :disabled="busy !== null"
            @click="verify"
          >
            核验运行记录
          </el-button>
        </div>
      </template>
      <p class="muted">
        {{ run.provider }} {{ run.model }} · 调模型 {{ run.modelTurns }} 次 · 工具 {{ run.steps.length }} 次 ·
        {{ run.latencyMs }} ms · 存证 {{ run.anchorStatus }}。运行完成后才返回，下面按轮次逐步回放。
      </p>
      <el-alert
        v-if="flagged.length"
        type="error"
        :closable="false"
        data-test="injection-summary"
        :title="`${flagged.length} 步结果里有疑似提示词注入，已由守卫标注为数据交给模型（不照做）`"
      />
      <el-alert
        v-if="verification && verdict"
        :type="verdict.type"
        :closable="false"
        data-test="verification"
        :title="verdict.text"
      />
      <el-timeline class="steps">
        <el-timeline-item
          v-for="group in turns"
          :key="group.turn"
          :timestamp="`第 ${group.turn} 轮`"
          placement="top"
        >
          <div
            v-for="(step, i) in group.steps"
            :key="i"
            class="step"
            :class="{ flagged: (step.injectionSignals ?? []).length > 0, failed: step.failed }"
            data-test="step"
          >
            <div class="step-head">
              <code class="tool">{{ step.tool }}</code>
              <el-tag
                v-if="step.failed"
                size="small"
                type="warning"
              >
                调用失败
              </el-tag>
              <el-tag
                v-for="signal in step.injectionSignals ?? []"
                :key="signal"
                size="small"
                type="danger"
                data-test="signal"
              >
                注入：{{ signalText(signal) }}
              </el-tag>
              <span class="muted">{{ step.latencyMs }} ms · 结果 {{ step.resultChars }} 字 · sha256 {{ step.resultSha256.slice(0, 12) }}…</span>
            </div>
            <code class="args">{{ step.arguments }}<span v-if="step.argumentsTruncated">…（已截断）</span></code>
          </div>
        </el-timeline-item>
      </el-timeline>
      <div
        v-if="run.answer && !proposal"
        class="answer"
        data-test="answer"
      >
        <strong>回答</strong>
        <p>{{ run.answer }}</p>
      </div>
    </el-card>
  </div>
</template>

<style scoped>
.block { margin-top: 16px; }
.head { display: flex; justify-content: space-between; align-items: center; }
.advice { display: flex; align-items: center; gap: 12px; margin-bottom: 8px; }
.decide { margin-top: 16px; display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
.decide .el-input { width: 360px; }
.decide p { flex-basis: 100%; margin: 4px 0; }
.step { border: 1px solid #ebeef5; border-radius: 4px; padding: 6px 10px; margin-bottom: 6px; }
.step.flagged { border-color: #f56c6c; background: #fef0f0; }
.step.failed { border-style: dashed; }
.step-head { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.tool { font-weight: 600; }
.args { display: block; font-size: 12px; color: #606266; margin-top: 4px; word-break: break-all; white-space: pre-wrap; }
.answer p { white-space: pre-wrap; }
.muted { color: #909399; }
</style>
