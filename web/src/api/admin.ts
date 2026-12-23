import type { ApiClient } from './client'

/** One day, caller, served model and currency (llm-gateway, T406/T621). Amounts are decimal strings, null when unknown. */
export interface UsageItem {
  date: string
  callerId: string
  /** Null when no provider answered. */
  provider: string | null
  model: string | null
  currency: string | null
  requests: number
  cacheHits: number
  failures: number
  promptTokens: number
  completionTokens: number
  totalTokens: number
  cost: string | null
  savedCost: string | null
  priceMissingRequests: number
  usageMissingRequests: number
}

export interface UsageReport {
  from: string
  to: string
  callerId: string | null
  items: UsageItem[]
  totals: { currency: string, requests: number, cost: string | null, savedCost: string | null }[]
}

/** What the cache did with the requests of one caller, endpoint and requested model. */
export interface CacheItem {
  callerId: string
  endpoint: string
  provider: string
  model: string
  requests: number
  /** Semantic hits included. */
  hits: number
  /** The same question in other words (T625, ADR-0049). */
  semanticHits: number
  misses: number
  skipped: number
  bypassed: number
  unavailable: number
  disabled: number
  savedTokens: number
}

export interface CacheReport {
  from: string
  to: string
  items: CacheItem[]
}

export type MessageSource = 'ledger' | 'scf-core'

/** A failed message of either service (T615, ADR-0039), in one shape for one table. */
export interface FailedMessage {
  source: MessageSource
  id: string
  kind: 'STATE_CHANGE' | 'ANCHOR'
  businessKey: string
  from: string | null
  to: string | null
  hash: string | null
  status: string
  attempts: number
  errorCode: string | null
  createdAt: string
}

export interface OperatorAction {
  action: 'REPLAY' | 'DISCARD'
  operatorId: string
  reason: string | null
  fromStatus: string
  fromErrorCode: string | null
  createdAt: string
}

export interface FailedMessageDetail {
  message: FailedMessage
  lastError: string | null
  actions: OperatorAction[]
}

/** ledger's MessageView, as far as this page reads it. */
export interface LedgerMessageView {
  messageId: number
  kind: 'STATE_CHANGE' | 'ANCHOR'
  businessKey: string
  hash: string | null
  from: string | null
  to: string | null
  status: string
  attempts: number
  lastErrorCode: string | null
  createdAt: string
}

/** scf-core's OutboxMessageView, as far as this page reads it. */
export interface OutboxMessageView {
  id: string
  type: 'STATE_CHANGE' | 'ANCHOR'
  businessKey: string
  hash: string | null
  from: string | null
  to: string | null
  status: string
  attempts: number
  lastErrorCode: string | null
  createdAt: string
}

type AnyView = LedgerMessageView | OutboxMessageView
interface AnyDetail { message: AnyView, lastError: string | null, actions: OperatorAction[] }

const MESSAGES_PATH: Record<MessageSource, string> = {
  ledger: '/api/ledger/ops/messages',
  'scf-core': '/api/scf/ops/outbox',
}

/** Rows per service and request; both list oldest first, by id. */
export const PAGE_SIZE = 50

function toMessage(source: MessageSource, view: AnyView): FailedMessage {
  return {
    source,
    id: 'messageId' in view ? String(view.messageId) : view.id,
    kind: 'kind' in view ? view.kind : view.type,
    businessKey: view.businessKey,
    from: view.from,
    to: view.to,
    hash: view.hash,
    status: view.status,
    attempts: view.attempts,
    errorCode: view.lastErrorCode,
    createdAt: view.createdAt,
  }
}

const toDetail = (source: MessageSource, detail: AnyDetail): FailedMessageDetail =>
  ({ ...detail, message: toMessage(source, detail.message) })

const messagePath = (m: Pick<FailedMessage, 'source' | 'id'>) =>
  `${MESSAGES_PATH[m.source]}/${encodeURIComponent(m.id)}`

export const admin = {
  usage: (api: ApiClient, from: string, to: string) =>
    api.request<UsageReport>(`/api/llm-gateway/ops/usage?from=${from}&to=${to}`),

  cache: (api: ApiClient, from: string, to: string) =>
    api.request<CacheReport>(`/api/llm-gateway/ops/cache?from=${from}&to=${to}`),

  /** One page of what waits for a person, after the given id. */
  messages: async (api: ApiClient, source: MessageSource, afterId = '0'): Promise<FailedMessage[]> =>
    (await api.request<AnyView[]>(`${MESSAGES_PATH[source]}?afterId=${afterId}&limit=${PAGE_SIZE}`))
      .map((view) => toMessage(source, view)),

  message: async (api: ApiClient, m: Pick<FailedMessage, 'source' | 'id'>) =>
    toDetail(m.source, await api.request<AnyDetail>(messagePath(m))),

  replay: async (api: ApiClient, m: Pick<FailedMessage, 'source' | 'id'>) =>
    toDetail(m.source, await api.request<AnyDetail>(`${messagePath(m)}/replay`, { method: 'POST' })),

  discard: async (api: ApiClient, m: Pick<FailedMessage, 'source' | 'id'>, reason: string) =>
    toDetail(m.source, await api.request<AnyDetail>(`${messagePath(m)}/discard`, { method: 'POST', body: { reason } })),
}

/** Share of the cacheable requests answered from the cache; null when none was looked up. */
export function hitRate(item: Pick<CacheItem, 'hits' | 'misses'>): number | null {
  const lookups = item.hits + item.misses
  return lookups === 0 ? null : item.hits / lookups
}

export function sumCache(items: readonly CacheItem[]): Omit<CacheItem, 'callerId' | 'endpoint' | 'provider' | 'model'> {
  const total = { requests: 0, hits: 0, semanticHits: 0, misses: 0, skipped: 0, bypassed: 0, unavailable: 0, disabled: 0, savedTokens: 0 }
  for (const item of items) {
    for (const key of Object.keys(total) as (keyof typeof total)[]) total[key] += item[key]
  }
  return total
}

export const percent = (rate: number | null): string => (rate === null ? '—' : `${(rate * 100).toFixed(1)}%`)

/** The server's exact decimal without trailing zeros (at least two decimals); never parsed into a float. */
export function amount(value: string | null, currency: string | null): string {
  if (value === null) return '未知'
  const [whole, fraction = ''] = value.split('.')
  const digits = fraction.replace(/0+$/, '').padEnd(2, '0')
  return `${whole}.${digits} ${currency ?? ''}`.trimEnd()
}

/** `days` UTC days ending today: usage is filed under UTC dates. */
export function lastDays(days: number, now: number = Date.now()): [string, string] {
  const day = (offset: number) => new Date(now - offset * 86_400_000).toISOString().slice(0, 10)
  return [day(days - 1), day(0)]
}

/** Mirrors the server's limit of 31 days, both ends included. */
export const MAX_DAYS = 31

export function rangeDays(from: string, to: string): number {
  return Math.round((Date.parse(to) - Date.parse(from)) / 86_400_000) + 1
}

/** What to do about an error code (docs/observability/failed-messages.md, section 3). */
export function adviceFor(m: Pick<FailedMessage, 'source' | 'status' | 'errorCode'>): string {
  if (m.source === 'scf-core') return '先在 ledger 处理好同一业务键的消息，再重放这条'
  if (m.errorCode === 'LEDGER.STATE_MISMATCH') return '链上状态对不上：先处理同一业务键更早的消息，再重放；提示已过期就核对后丢弃'
  if (m.errorCode === 'LEDGER.HASH_CONFLICT') return '同一业务键已存了别的哈希，重放没有用：核对原件，确认无用后丢弃'
  if (m.errorCode === 'LEDGER.CHAIN_UNAVAILABLE') return '重试次数用完：确认链已恢复，然后重放'
  if (m.status === 'DEAD') return '程序错误：按服务日志修好后重放'
  return '重放不会改变结果：核对后丢弃'
}
