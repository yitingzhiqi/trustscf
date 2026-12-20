import type { ApiClient } from './client'

/**
 * risk-agent's public API through gateway-edge (T301–T305, T604). Every endpoint is for a FUNDER only. The agent
 * only advises: approval and rejection happen when a funder confirms a proposal, and risk-agent then calls
 * scf-core as that funder (ADR-0008, T303).
 */
export type Recommendation = 'APPROVE' | 'REJECT' | 'MANUAL_REVIEW'
export type RiskLevel = 'LOW' | 'MEDIUM' | 'HIGH'
export type Downgrade = 'TURN_LIMIT' | 'UNREADABLE' | 'UNVERIFIED_EVIDENCE'
export type ProposalStatus = 'PENDING' | 'DECIDING' | 'CONFIRMED' | 'STALE' | 'EXPIRED'
export type Decision = 'APPROVE' | 'REJECT'
export type RunOutcome = 'ANSWERED' | 'TURN_LIMIT'
export type AnchorStatus = 'PENDING' | 'SUBMITTED' | 'REJECTED'

export interface Evidence {
  tool: string
  field: string
  value: string
  /** True when a successful call of this tool in the same run returned both the field and the value. */
  verified: boolean
}

export interface RiskAdvice {
  recommendation: Recommendation
  riskLevel: RiskLevel | null
  summary: string | null
  reasons: string[]
  evidence: Evidence[]
  downgrade: Downgrade | null
}

export interface Proposal {
  id: string
  runId: string
  receivableId: string
  financingId: string
  status: ProposalStatus
  recommendation: Recommendation
  advice: RiskAdvice
  financingAtReview: { status: string, amount: number, updatedAt: string }
  expiresAt: string
  decision: Decision | null
  decidedBy: string | null
  decisionReason: string | null
  overridesAdvice: boolean | null
  financingStatusAfterDecision: string | null
  createdAt: string
  decidedAt: string | null
}

export interface RunStep {
  turn: number
  tool: string
  arguments: string
  argumentsTruncated: boolean
  failed: boolean
  resultSha256: string
  resultChars: number
  latencyMs: number
  /** Signals the prompt injection guard raised on this step's result (ADR-0020); empty when it passed clean. */
  injectionSignals?: string[]
}

export interface Run {
  runId: string
  outcome: RunOutcome | null
  answer: string | null
  provider: string | null
  model: string | null
  modelTurns: number | null
  steps: RunStep[]
  inputTokens: number | null
  outputTokens: number | null
  latencyMs: number | null
  anchorStatus: AnchorStatus | null
  summarySha256: string | null
  /** Only on GET /runs/{id}: RUNNING, COMPLETED or FAILED. */
  status?: 'RUNNING' | 'COMPLETED' | 'FAILED'
}

export interface RunVerification {
  runId: string
  storedSha256: string
  recomputedSha256: string
  ledgerStatus: 'MATCH' | 'MISMATCH' | 'NOT_ANCHORED'
  intact: boolean
}

const BASE = '/api/risk-agent'
const SCF_ID = /^[1-9][0-9]{0,18}$/
const RUN_ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/

function scfId(value: string): string {
  if (!SCF_ID.test(value)) throw new Error(`not an scf-core id: ${value}`)
  return value
}

function runId(value: string): string {
  if (!RUN_ID.test(value)) throw new Error(`not a run id: ${value}`)
  return value
}

export const riskAgent = {
  review: (api: ApiClient, key: string, receivableId: string, financingId: string) =>
    api.request<Proposal>(`${BASE}/financing-reviews`, {
      method: 'POST',
      headers: { 'Idempotency-Key': key },
      body: { receivableId: scfId(receivableId), financingId: scfId(financingId) },
    }),
  proposal: (api: ApiClient, id: string) => api.request<Proposal>(`${BASE}/proposals/${scfId(id)}`),
  decide: (api: ApiClient, id: string, decision: Decision, reason?: string) =>
    api.request<Proposal>(`${BASE}/proposals/${scfId(id)}/decision`, {
      method: 'POST',
      body: reason ? { decision, reason } : { decision },
    }),
  ask: (api: ApiClient, key: string, question: string) =>
    api.request<Run>(`${BASE}/runs`, { method: 'POST', headers: { 'Idempotency-Key': key }, body: { question } }),
  run: (api: ApiClient, id: string) => api.request<Run>(`${BASE}/runs/${runId(id)}`),
  verify: (api: ApiClient, id: string) => api.request<RunVerification>(`${BASE}/runs/${runId(id)}/verification`),
}

/** Only a PENDING proposal can be decided; a DECIDING one only again with the decision already taken. */
export function canDecide(proposal: Proposal, decision: Decision, now: number = Date.now()): boolean {
  if (proposal.status === 'DECIDING') return proposal.decision === decision
  return proposal.status === 'PENDING' && !expired(proposal, now)
}

export function expired(proposal: Proposal, now: number = Date.now()): boolean {
  const at = Date.parse(proposal.expiresAt)
  return !Number.isNaN(at) && now >= at
}

/** Same rule as risk-agent's Proposal.overrides: differing from the advice, or deciding MANUAL_REVIEW, needs a reason. */
export function reasonRequired(recommendation: Recommendation, decision: Decision): boolean {
  return recommendation === 'MANUAL_REVIEW' || recommendation !== decision
}

/** Steps grouped by model turn, in order: what the model asked for each time it was called. */
export function stepsByTurn(steps: readonly RunStep[]): { turn: number, steps: RunStep[] }[] {
  const turns = new Map<number, RunStep[]>()
  for (const step of steps) {
    const list = turns.get(step.turn) ?? []
    list.push(step)
    turns.set(step.turn, list)
  }
  return [...turns.entries()].sort(([a], [b]) => a - b).map(([turn, list]) => ({ turn, steps: list }))
}

export function flaggedSteps(steps: readonly RunStep[]): RunStep[] {
  return steps.filter((s) => (s.injectionSignals ?? []).length > 0)
}

export const RECOMMENDATION_TEXT: Record<Recommendation, string> = {
  APPROVE: '建议批准', REJECT: '建议拒绝', MANUAL_REVIEW: '转人工复核',
}

export const RISK_TEXT: Record<RiskLevel, string> = { LOW: '低风险', MEDIUM: '中风险', HIGH: '高风险' }

export const STATUS_TEXT: Record<ProposalStatus, string> = {
  PENDING: '待资金方确认',
  DECIDING: '已确认，正在提交 scf-core',
  CONFIRMED: '已执行',
  STALE: '融资已变化，建议作废',
  EXPIRED: '已过期',
}

export const DOWNGRADE_TEXT: Record<Downgrade, string> = {
  TURN_LIMIT: '达到轮次上限仍未作答',
  UNREADABLE: '回答不是约定的 JSON 格式',
  UNVERIFIED_EVIDENCE: '有依据在本次工具结果里找不到',
}

export const SIGNAL_TEXT: Record<string, string> = {
  HIDDEN_CHARACTERS: '不可见字符',
  ROLE_TOKENS: '对话模板标记',
  IGNORE_INSTRUCTIONS: '要求忽略指令',
  ROLE_OVERRIDE: '改写角色',
  PROMPT_MARKER: '伪装系统提示',
  ACTION_DIRECTIVE: '对助手下命令',
  CONCEALMENT: '要求隐瞒',
}

export const DECISION_ERROR_TEXT: Record<string, string> = {
  'RISK_AGENT.PROPOSAL_STALE': '评估之后融资已变化（状态、金额或更新时间不同），这条建议作废，请重新评估',
  'RISK_AGENT.PROPOSAL_EXPIRED': '建议已过期，请重新评估',
  'RISK_AGENT.PROPOSAL_DECIDED': '这条建议已按另一决定处理',
  'RISK_AGENT.PROPOSAL_BUSY': '另一个确认正在处理，请稍后刷新',
  'RISK_AGENT.REASON_REQUIRED': '与建议不同或建议为转人工时必须写理由',
  'RISK_AGENT.SCF_CORE_UNAVAILABLE': 'scf-core 暂时不可用，可用同一决定重试',
  'RISK_AGENT.FINANCING_NOT_REVIEWABLE': '只有待审批（REQUESTED）的融资能评估',
}

/**
 * What this tab remembers of the risk page, in sessionStorage like the financing flow: no token, gone with the tab.
 * A request whose outcome is unknown keeps its key, so a retry resends exactly it (risk-agent replays by key).
 */
export interface RiskPageState {
  proposalId?: string
  pendingReview?: { key: string, receivableId: string, financingId: string }
  runId?: string
  pendingQuestion?: { key: string, question: string }
}

export const RISK_STORAGE_KEY = 'trustscf.risk-agent'

export function loadRiskState(storage: Storage = sessionStorage): RiskPageState {
  const raw = storage.getItem(RISK_STORAGE_KEY)
  if (!raw) return {}
  try {
    const value = JSON.parse(raw) as unknown
    if (value && typeof value === 'object' && !Array.isArray(value)) return value as RiskPageState
  } catch {
    // Corrupt entry: start over.
  }
  storage.removeItem(RISK_STORAGE_KEY)
  return {}
}

export function saveRiskState(state: RiskPageState, storage: Storage = sessionStorage): void {
  storage.setItem(RISK_STORAGE_KEY, JSON.stringify(state))
}
