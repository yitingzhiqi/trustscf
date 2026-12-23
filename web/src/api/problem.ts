/**
 * Platform error shape (RFC 9457 + code + requestId, ADR-005), as gateway-edge and every service
 * return it. Whatever comes back, callers always get a status and a title to show.
 */
export interface ApiProblem {
  /** HTTP status; 0 when the request never got an answer (network error). */
  status: number
  title: string
  code?: string
  requestId?: string
  detail?: string
}

export class ApiError extends Error {
  readonly problem: ApiProblem

  constructor(problem: ApiProblem) {
    super(problem.title)
    this.name = 'ApiError'
    this.problem = problem
  }
}

/** What to show for anything a call threw. */
export function toProblem(e: unknown): ApiProblem {
  return e instanceof ApiError ? e.problem : { status: 0, title: String(e) }
}

function text(value: unknown): string | undefined {
  return typeof value === 'string' && value.length > 0 ? value : undefined
}

/** Reads a non-2xx response into an ApiProblem, falling back to the status line when the body is not JSON. */
export async function readProblem(response: Response): Promise<ApiProblem> {
  const fallback: ApiProblem = {
    status: response.status,
    title: response.statusText || `HTTP ${response.status}`,
    requestId: response.headers.get('X-Request-Id') ?? undefined,
  }
  let body: unknown
  try {
    body = await response.json()
  } catch {
    return fallback
  }
  if (body === null || typeof body !== 'object') {
    return fallback
  }
  const record = body as Record<string, unknown>
  return {
    status: typeof record.status === 'number' ? record.status : response.status,
    title: text(record.title) ?? fallback.title,
    code: text(record.code),
    requestId: text(record.requestId) ?? fallback.requestId,
    detail: text(record.detail),
  }
}

export const NETWORK_PROBLEM: ApiProblem = { status: 0, title: '无法连接网关，请检查服务是否启动' }

/** The connection closed before the last event of a stream. */
export const BROKEN_STREAM_PROBLEM: ApiProblem = { status: 0, title: '连接中断，回答没有传完，请重新提问' }

/** One line for a message box: title, code and requestId (so a failure can be found in the logs). */
export function describeProblem(problem: ApiProblem): string {
  const parts = [`${problem.title}`]
  if (problem.status > 0) parts.push(`HTTP ${problem.status}`)
  if (problem.code) parts.push(problem.code)
  if (problem.requestId) parts.push(`requestId ${problem.requestId}`)
  return parts.join(' · ')
}
