import type { BatchWindows } from '../api/iot'
import type { ApiProblem } from '../api/problem'
import type { ReconRun } from '../api/reconcile'
import type { Proposal } from '../api/riskAgent'
import type { FinancingView, OrderView, ReceivableView } from '../api/scf'

/**
 * The overview's story of one shipment: seven stages read from five services, like a read model assembled
 * from several sources. Each stage is derived only from what the services returned; nothing is stored here.
 */
export type StageId = 'ship' | 'anchor' | 'receive' | 'confirm' | 'finance' | 'settle' | 'reconcile'
export type StageState = 'done' | 'active' | 'todo' | 'error'

export interface Stage {
  id: StageId
  title: string
  state: StageState
  detail: string
  /** Page where this stage is shown in detail. */
  page: string
}

/** One source's answer: the value, null when it does not exist (yet), or the problem that hid it. */
export type Loaded<T> = { value: T | null, problem?: ApiProblem }

export interface OverviewData {
  order: Loaded<OrderView>
  receivable: Loaded<ReceivableView>
  financing: Loaded<FinancingView>
  windows: Loaded<BatchWindows>
  recon: Loaded<ReconRun>
  /** The tab's last risk proposal, when it is about this financing. */
  proposal: Loaded<Proposal>
}

const MISMATCH = 'OVERVIEW.MISMATCH'

const RECEIVABLE_CONFIRMED = new Set(['CONFIRMED', 'FINANCING_REQUESTED', 'FINANCED', 'SETTLED'])

export function problemText(problem: ApiProblem): string {
  if (problem.code === MISMATCH) return `${problem.title}，请核对填写的编号`
  if (problem.status === 403) return '当前角色无权查看（用资金方登录可看全部）'
  if (problem.status === 404) return '没有找到'
  return `读取失败：${problem.title}${problem.status ? `（HTTP ${problem.status}）` : ''}`
}

function failed<T>(loaded: Loaded<T>, id: StageId, title: string, page: string): Stage | null {
  return loaded.problem ? { id, title, page, state: 'error', detail: problemText(loaded.problem) } : null
}

/**
 * The ids are typed in separately, so they may name records of different shipments. A receivable of another
 * order, or a financing of another receivable, is shown as a mismatch instead of being mixed into this story.
 */
function linked(data: OverviewData): OverviewData {
  const order = data.order.value
  const receivable = data.receivable.value
  const financing = data.financing.value
  let result = data
  if (order && receivable && receivable.orderId !== order.id) {
    const problem = { status: 0, title: `应收 ${receivable.id} 不属于订单 ${order.id}`, code: MISMATCH }
    result = { ...result, receivable: { value: null, problem } }
  }
  const keptReceivable = result.receivable.value
  if (financing && (result.receivable.problem?.code === MISMATCH
    || (keptReceivable !== null && financing.receivableId !== keptReceivable.id))) {
    const problem = { status: 0, title: `融资 ${financing.id} 不属于这笔应收`, code: MISMATCH }
    result = { ...result, financing: { value: null, problem } }
  }
  return result
}


export function buildTimeline(input: OverviewData): Stage[] {
  const data = linked(input)
  const order = data.order.value
  const receivable = data.receivable.value
  const financing = data.financing.value

  const ship: Stage = failed(data.order, 'ship', '发货', '/financing') ?? (() => {
    if (!order) return { id: 'ship', title: '发货', page: '/financing', state: 'todo', detail: '还没有订单' } as Stage
    const shipped = order.status === 'SHIPPED' || order.status === 'RECEIVED'
    return {
      id: 'ship', title: '发货', page: '/financing',
      state: order.status === 'CANCELLED' ? 'error' : shipped ? 'done' : 'active',
      detail: `订单 ${order.orderNo} · 批次 ${order.batchNo ?? '无'} · ${order.status}`,
    }
  })()

  const anchor: Stage = failed(data.windows, 'anchor', '读数上链', '/iot') ?? (() => {
    const windows = data.windows.value?.windows ?? []
    if (windows.length === 0) {
      return { id: 'anchor', title: '读数上链', page: '/iot', state: 'todo', detail: order?.batchNo ? '该批次还没有读数窗口' : '订单没有批次号' } as Stage
    }
    const anchored = windows.filter((w) => w.anchorStatus === 'SUCCEEDED').length
    const excursions = windows.reduce((sum, w) => sum + w.excursionReadings, 0)
    // iot-ingest returns at most a fixed number of windows; a truncated answer cannot prove the whole batch.
    if (data.windows.value?.truncated) {
      return {
        id: 'anchor', title: '读数上链', page: '/iot', state: 'active',
        detail: `批次过长，只读到前 ${windows.length} 个窗口（其中已上链 ${anchored}，超温读数 ${excursions}），完整情况见设备页`,
      }
    }
    return {
      id: 'anchor', title: '读数上链', page: '/iot', state: anchored === windows.length ? 'done' : 'active',
      detail: `${windows.length} 个窗口，已上链 ${anchored}，超温读数 ${excursions}`,
    }
  })()

  const receive: Stage = order?.status === 'RECEIVED'
    ? { id: 'receive', title: '收货', page: '/financing', state: 'done', detail: receivable ? `生成应收 ${receivable.receivableNo}` : '已收货' }
    : { id: 'receive', title: '收货', page: '/financing', state: order?.status === 'SHIPPED' ? 'active' : 'todo', detail: '待买方收货' }

  const confirm: Stage = failed(data.receivable, 'confirm', '应收确权', '/financing') ?? (receivable
    ? {
        id: 'confirm', title: '应收确权', page: '/financing',
        state: RECEIVABLE_CONFIRMED.has(receivable.status) ? 'done' : receivable.status === 'CANCELLED' ? 'error' : 'active',
        detail: `${receivable.receivableNo} · ${receivable.amount} ${receivable.currency} · ${receivable.status}`,
      }
    : { id: 'confirm', title: '应收确权', page: '/financing', state: 'todo', detail: '还没有应收' })

  const proposal = data.proposal.value
  const advice = proposal && financing && proposal.financingId === financing.id
    ? `；风控建议 ${proposal.recommendation}${proposal.decision ? `，资金方确认 ${proposal.decision}` : `（${proposal.status}）`}`
    : ''
  const finance: Stage = failed(data.financing, 'finance', '融资', '/risk-agent') ?? (financing
    ? {
        id: 'finance', title: '融资', page: '/risk-agent',
        state: financing.status === 'DISBURSED' || financing.status === 'SETTLED' ? 'done'
          : financing.status === 'REJECTED' ? 'error' : 'active',
        detail: `${financing.financingNo} · ${financing.amount} · ${financing.status}${advice}`,
      }
    : { id: 'finance', title: '融资', page: '/risk-agent', state: 'todo', detail: '还没有融资申请' })

  const settle: Stage = financing?.status === 'SETTLED'
    ? { id: 'settle', title: '结清', page: '/financing', state: 'done', detail: '买方已付款，融资结清' }
    : { id: 'settle', title: '结清', page: '/financing', state: financing?.status === 'DISBURSED' ? 'active' : 'todo', detail: '待到期付款' }

  const reconcile: Stage = failed(data.recon, 'reconcile', '四方对账', '/reconcile') ?? (data.recon.value
    ? {
        id: 'reconcile', title: '四方对账', page: '/reconcile', state: 'done',
        detail: `最近一次 ${data.recon.value.documentCount} 份单据，差异 ${data.recon.value.discrepancyCount} 条`,
      }
    : { id: 'reconcile', title: '四方对账', page: '/reconcile', state: 'todo', detail: '该批次还没有对账' })

  return [ship, anchor, receive, confirm, finance, settle, reconcile]
}
