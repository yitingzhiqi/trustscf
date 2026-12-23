import type { ApiClient } from './client'
import { ApiError, BROKEN_STREAM_PROBLEM, type ApiProblem } from './problem'

/** knowledge's public API through gateway-edge (T205, T206, T209; services/knowledge/README.md). */
export type KnowledgeDocType = 'CONTRACT' | 'POLICY' | 'OTHER'

export type RefusalReason = 'NO_EVIDENCE' | 'EVIDENCE_REJECTED' | 'MODEL_DECLINED' | 'NO_CITATION'

export type WarningType =
  | 'DOCUMENT_TAMPERED' | 'ORIGINAL_MISSING' | 'PASSAGE_MISMATCH' | 'VERSION_UNKNOWN'
  | 'DOCUMENT_NOT_ANCHORED' | 'UNKNOWN_CITATION' | 'ANSWER_TRUNCATED'

export interface Citation {
  number: number
  chunkId: string
  docId: string
  version: number
  title: string
  section: string
  /** Exactly original.substring(startOffset, endOffset) of that version (UTF-16 offsets, as in Java and JS). */
  text: string
  startOffset: number
  endOffset: number
  contentHash: string
  verification: 'VERIFIED' | 'NOT_ANCHORED'
}

export interface Degradation {
  stage: 'VECTOR' | 'VECTOR_PRIMARY' | 'RERANK' | 'DOCUMENT_RERANK' | 'RERANK_PRIMARY'
  reason: string
}

export interface Answer {
  answered: boolean
  answer: string
  refusalReason: RefusalReason | null
  citations: Citation[]
  warnings: { type: WarningType; docId: string | null; version: number | null; message: string }[]
  reranked: boolean
  degraded: Degradation[]
}

export interface SearchHit {
  rank: number
  chunkId: string
  docId: string
  version: number
  title: string
  section: string
  text: string
  rrfScore: number
  rerankScore: number | null
  documentScore: number | null
  vectorRank: number | null
  keywordRank: number | null
}

export interface SearchDebug {
  vector: { rank: number; chunkId: string; score: number }[]
  keyword: { rank: number; chunkId: string; score: number }[]
  fused: { chunkId: string; rrfScore: number; vectorRank: number | null; keywordRank: number | null; stale: boolean }[]
  reranked: { chunkId: string; chunkScore: number; documentScore: number | null; combined: number }[]
}

export interface SearchResult {
  hits: SearchHit[]
  reranked: boolean
  degraded: Degradation[]
  staleDropped: number
  debug: SearchDebug | null
}

export interface DocumentVerification {
  docId: string
  version: number
  anchorKey: string
  status: 'MATCH' | 'MISMATCH' | 'NOT_ANCHORED' | 'ORIGINAL_MISSING'
  recordedHash: string
  storedHash: string | null
  onChainHash: string | null
}

/** knowledge's DocumentIds.DOC_ID. */
export const DOC_ID = /^[a-z0-9][a-z0-9-]{0,47}$/
export const MAX_QUESTION = 500

function version(docId: string, v: number): string {
  if (!DOC_ID.test(docId) || !Number.isSafeInteger(v) || v < 1) throw new Error(`not a document version: ${docId}:v${v}`)
  return `/api/knowledge/documents/${docId}/versions/${v}`
}

function question(text: string): string {
  const q = text.trim()
  if (q.length === 0 || q.length > MAX_QUESTION) throw new Error(`a question has 1 to ${MAX_QUESTION} characters`)
  return q
}

export const knowledge = {
  /**
   * Read-only, so no idempotency key: asking twice changes nothing (AnswerController). `onText` gets the answer's
   * pieces while the model writes them; the returned answer replaces them, as it may turn out to be a refusal.
   */
  async answer(api: ApiClient, text: string, docType: KnowledgeDocType | undefined, onText: (piece: string) => void,
    signal?: AbortSignal): Promise<Answer> {
    let result: Answer | undefined
    await api.stream('/api/knowledge/answer/stream', {
      body: { question: question(text), docType },
      signal,
      onEvent({ name, data }) {
        if (name === 'delta') onText((JSON.parse(data) as { text: string }).text)
        else if (name === 'result') result = JSON.parse(data) as Answer
        else if (name === 'error') throw new ApiError(JSON.parse(data) as ApiProblem)
      },
    })
    if (!result) throw new ApiError({ ...BROKEN_STREAM_PROBLEM })
    return result
  },
  /** The same search the answer starts with, with every route's candidates (T209 debug output). */
  searchDebug: (api: ApiClient, text: string, docType?: KnowledgeDocType) =>
    api.request<SearchResult>('/api/knowledge/search', {
      method: 'POST',
      body: { query: question(text), topK: 8, docType, debug: true },
    }),
  /** The original, as stored in S3. */
  content: (api: ApiClient, docId: string, v: number) =>
    api.request<string>(`${version(docId, v)}/content`, { responseType: 'text' }),
  /** Re-hashes the original from S3 and compares it with the chain. */
  verify: (api: ApiClient, docId: string, v: number) =>
    api.request<DocumentVerification>(`${version(docId, v)}/verification`),
}

/** A piece of the answer text: plain text, or a [n] marker pointing at a citation. */
export type AnswerPart = { text: string } | { cite: number }

/** Splits "单价 75790 元 [1][2]。" into text and citation markers; numbers without a citation stay text. */
export function splitAnswer(answer: string, citations: readonly Citation[]): AnswerPart[] {
  const known = new Set(citations.map((c) => c.number))
  const parts: AnswerPart[] = []
  let last = 0
  for (const m of answer.matchAll(/\[(\d{1,3})\]/g)) {
    const n = Number(m[1])
    if (!known.has(n)) continue
    if (m.index > last) parts.push({ text: answer.slice(last, m.index) })
    parts.push({ cite: n })
    last = m.index + m[0].length
  }
  if (last < answer.length) parts.push({ text: answer.slice(last) })
  return parts
}

/** Citations grouped by document version, in order of first citation: one column per source when they disagree. */
export function citationsBySource(citations: readonly Citation[]): { docId: string; version: number; title: string; citations: Citation[] }[] {
  const groups = new Map<string, { docId: string; version: number; title: string; citations: Citation[] }>()
  for (const c of [...citations].sort((a, b) => a.number - b.number)) {
    const key = `${c.docId}:v${c.version}`
    let g = groups.get(key)
    if (!g) {
      g = { docId: c.docId, version: c.version, title: c.title, citations: [] }
      groups.set(key, g)
    }
    g.citations.push(c)
  }
  return [...groups.values()]
}

/** The original cut around one passage, so the passage can be marked where it really is. */
export function locate(original: string, citation: Citation): { before: string; passage: string; after: string; exact: boolean } {
  const passage = original.slice(citation.startOffset, citation.endOffset)
  return {
    before: original.slice(0, citation.startOffset),
    passage,
    after: original.slice(citation.endOffset),
    // False when the stored original no longer has the cited text at its offsets (changed after the answer).
    exact: passage === citation.text,
  }
}

export const REFUSAL_TEXT: Record<RefusalReason, string> = {
  NO_EVIDENCE: '资料里没有找到足够相关的内容，没有调用模型',
  EVIDENCE_REJECTED: '找到的段落所在文档都没通过核验（原文被改或缺失），没有调用模型',
  MODEL_DECLINED: '模型判断这些段落回答不了这个问题',
  NO_CITATION: '模型的回答没有引用任何段落，不可信，已拒答',
}

export const WARNING_TEXT: Record<WarningType, string> = {
  DOCUMENT_TAMPERED: '原文在导入后被改过，已剔除',
  ORIGINAL_MISSING: '对象存储里找不到原文，已剔除',
  PASSAGE_MISMATCH: '索引里的段落与原文对不上，已剔除',
  VERSION_UNKNOWN: '库里没有这个版本，已剔除',
  DOCUMENT_NOT_ANCHORED: '还没上链，引用标为未存证',
  UNKNOWN_CITATION: '模型引用了不存在的段落编号，已删去',
  ANSWER_TRUNCATED: '回答达到长度上限，可能不完整',
}
