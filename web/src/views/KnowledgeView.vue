<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref } from 'vue'
import { useApi } from '../api/client'
import {
  citationsBySource, knowledge, locate, MAX_QUESTION, REFUSAL_TEXT, splitAnswer, WARNING_TEXT, type Answer,
  type Citation, type DocumentVerification, type KnowledgeDocType, type SearchResult,
} from '../api/knowledge'
import { ApiError, describeProblem, type ApiProblem } from '../api/problem'

const api = useApi()

/** The P2 demo's questions (docs/demo/p2.md B1–B3): current terms, contract against policy, nothing to go on. */
const EXAMPLES = [
  '《冷链水果采购合同（芒果，第 1 号）》现在的单价是多少？',
  '合同允许单次超温多久？温控制度规定连续超温多久告警？',
  '合同约定的运输保险由哪家保险公司承保？',
]

const question = ref(EXAMPLES[0]!)
/** 'ALL' rather than '': Element Plus shows an empty-string value as no selection. */
const docType = ref<KnowledgeDocType | 'ALL'>('ALL')
const asking = ref(false)
/** The question and scope the shown answer came from; the debug panel explains that search, not the form's current state. */
const asked = ref<{ question: string; docType: KnowledgeDocType | undefined } | null>(null)
const answer = ref<Answer | null>(null)
/** The answer so far, while the model is writing it; replaced by the checked answer at the end. */
const draft = ref('')
const problem = ref<ApiProblem | null>(null)

const debug = ref<SearchResult | null>(null)
const debugLoading = ref(false)
const debugProblem = ref<ApiProblem | null>(null)
const debugOpen = ref<string[]>([])

/** The original shown in the drawer, with the cited passage marked. */
const viewer = ref<{ citation: Citation; original: string | null; problem: ApiProblem | null } | null>(null)
const viewerOpen = ref(false)
const verification = ref<DocumentVerification | ApiProblem | null>(null)
const verifying = ref(false)

const parts = computed(() => (answer.value ? splitAnswer(answer.value.answer, answer.value.citations) : []))
const sources = computed(() => citationsBySource(answer.value?.citations ?? []))
const located = computed(() =>
  viewer.value?.original != null ? locate(viewer.value.original, viewer.value.citation) : null)

function asProblem(e: unknown): ApiProblem {
  return e instanceof ApiError ? e.problem : { status: 0, title: e instanceof Error ? e.message : String(e) }
}

function scope(): KnowledgeDocType | undefined {
  return docType.value === 'ALL' ? undefined : docType.value
}

/**
 * Bumped by every question. Answers and debug searches that come back for an earlier question are
 * dropped, so the page never shows one question's results under another.
 */
let generation = 0
/** Closes the running question's connection, so nobody keeps writing an answer that will not be read. */
let running: AbortController | null = null

onBeforeUnmount(() => {
  generation++
  running?.abort()
})

async function ask() {
  const g = ++generation
  running?.abort()
  const controller = running = new AbortController()
  asking.value = true
  draft.value = ''
  problem.value = null
  answer.value = null
  asked.value = null
  debug.value = null
  debugLoading.value = false
  debugProblem.value = null
  debugOpen.value = []
  const q = question.value.trim()
  const docTypeAsked = scope()
  try {
    const result = await knowledge.answer(api, q, docTypeAsked, (piece) => {
      if (g === generation) draft.value += piece
    }, controller.signal)
    if (g !== generation) return
    answer.value = result
    asked.value = { question: q, docType: docTypeAsked }
  } catch (e) {
    if (g === generation) problem.value = asProblem(e)
  } finally {
    if (g === generation) {
      asking.value = false
      draft.value = ''
    }
  }
}

/** Search debug costs a model call (embedding and rerank), so it runs only when the panel is opened. */
async function onDebugToggle(open: string[]) {
  debugOpen.value = open
  if (!open.includes('debug') || debug.value || debugLoading.value || !asked.value) return
  const g = generation
  debugLoading.value = true
  debugProblem.value = null
  try {
    const result = await knowledge.searchDebug(api, asked.value.question, asked.value.docType)
    if (g === generation) debug.value = result
  } catch (e) {
    if (g === generation) debugProblem.value = asProblem(e)
  } finally {
    if (g === generation) debugLoading.value = false
  }
}

async function openOriginal(citation: Citation) {
  viewer.value = { citation, original: null, problem: null }
  verification.value = null
  verifying.value = false
  viewerOpen.value = true
  try {
    const original = await knowledge.content(api, citation.docId, citation.version)
    if (viewer.value?.citation === citation) viewer.value.original = original
    await scrollToPassage()
  } catch (e) {
    if (viewer.value?.citation === citation) viewer.value.problem = asProblem(e)
  }
}

/** Called when the text arrives and again when the drawer has finished opening, whichever is later. */
async function scrollToPassage() {
  await nextTick()
  document.querySelector('[data-test="passage"]')?.scrollIntoView?.({ block: 'center' })
}

function openNumber(n: number) {
  const c = answer.value?.citations.find((x) => x.number === n)
  if (c) void openOriginal(c)
}

async function verifyOriginal() {
  const c = viewer.value!.citation
  verifying.value = true
  // A late answer for a document the drawer no longer shows must not be shown under another one.
  const stillShown = () => viewer.value?.citation === c
  try {
    const result = await knowledge.verify(api, c.docId, c.version)
    if (stillShown()) verification.value = result
  } catch (e) {
    if (stillShown()) verification.value = asProblem(e)
  } finally {
    if (stillShown()) verifying.value = false
  }
}

function isVerification(v: DocumentVerification | ApiProblem | null): v is DocumentVerification {
  return v !== null && 'anchorKey' in v
}

const VERIFY_TEXT: Record<DocumentVerification['status'], string> = {
  MATCH: '原文与链上一致',
  MISMATCH: '原文被改过：对象存储里的哈希与链上不同',
  NOT_ANCHORED: '还没上链',
  ORIGINAL_MISSING: '对象存储里找不到原文',
}

const STAGE_TEXT: Record<string, string> = {
  VECTOR: '向量检索',
  VECTOR_PRIMARY: '首选向量模型',
  RERANK: '片段重排',
  DOCUMENT_RERANK: '文档重排',
  RERANK_PRIMARY: '首选重排模型',
}

function chunkLabel(chunkId: string): string {
  const hit = debug.value?.hits.find((h) => h.chunkId === chunkId)
  return hit ? `${hit.title} / ${hit.section}` : chunkId
}

function score(value: number | null | undefined, digits = 3): string {
  return value === null || value === undefined ? '—' : value.toFixed(digits)
}

function short(hash: string | null | undefined): string {
  return hash ? `${hash.slice(0, 16)}…` : '—'
}
</script>

<template>
  <div class="knowledge">
    <h2>文档问答</h2>
    <p class="muted">
      合同与制度导入时原文进对象存储、SHA-256 上链。提问时先混合检索（向量 + BM25，RRF 融合，模型重排），
      再逐份核验原文与链上哈希，只把核验过的段落交给模型；答案逐条引用，资料里没有就拒答。
    </p>

    <el-form @submit.prevent="ask">
      <el-form-item>
        <el-input
          v-model="question"
          data-test="question"
          type="textarea"
          :rows="2"
          :maxlength="MAX_QUESTION"
          show-word-limit
          placeholder="问合同或制度里的问题"
        />
      </el-form-item>
      <div class="ask-row">
        <el-select
          v-model="docType"
          data-test="doc-type"
          style="width: 140px"
        >
          <el-option
            label="全部文档"
            value="ALL"
          />
          <el-option
            label="只看合同"
            value="CONTRACT"
          />
          <el-option
            label="只看制度"
            value="POLICY"
          />
        </el-select>
        <el-button
          type="primary"
          native-type="submit"
          data-test="ask"
          :loading="asking"
          :disabled="question.trim().length === 0"
        >
          提问
        </el-button>
        <span class="muted">示例：</span>
        <el-button
          v-for="(q, i) in EXAMPLES"
          :key="q"
          link
          type="primary"
          :data-test="`example-${i}`"
          @click="question = q"
        >
          {{ ['现行单价', '合同与制度不一致', '资料里没有'][i] }}
        </el-button>
      </div>
    </el-form>

    <el-alert
      v-if="problem"
      data-test="problem"
      type="error"
      :closable="false"
      :title="describeProblem(problem)"
    />

    <el-card
      v-if="asking"
      shadow="never"
      class="card"
    >
      <template #header>
        <span>回答</span>
        <span
          class="muted tag"
          role="status"
          data-test="progress"
        >{{ draft ? '生成中，引用和提示在写完后显示' : '检索、核验原文，等模型给出第一处引用…' }}</span>
      </template>
      <p
        v-if="draft"
        class="answer"
        data-test="draft"
      >
        {{ draft }}
      </p>
    </el-card>

    <template v-if="answer">
      <el-alert
        v-for="(w, i) in answer.warnings"
        :key="i"
        data-test="warning"
        class="warning"
        :type="w.type === 'DOCUMENT_TAMPERED' || w.type === 'ORIGINAL_MISSING' || w.type === 'PASSAGE_MISMATCH' ? 'error' : 'warning'"
        :closable="false"
        :title="`${w.docId ? `${w.docId}${w.version ? `:v${w.version}` : ''}：` : ''}${WARNING_TEXT[w.type] ?? w.type}`"
        :description="w.message"
      />

      <el-card
        shadow="never"
        class="card"
      >
        <template #header>
          <span>回答</span>
          <el-tag
            v-for="d in answer.degraded"
            :key="d.stage"
            size="small"
            type="warning"
            class="tag"
            data-test="degraded"
          >
            {{ STAGE_TEXT[d.stage] ?? d.stage }}已降级：{{ d.reason }}
          </el-tag>
        </template>

        <div
          v-if="!answer.answered"
          data-test="refusal"
        >
          <el-alert
            type="info"
            :closable="false"
            show-icon
            :title="answer.answer"
            :description="answer.refusalReason ? `拒答原因：${REFUSAL_TEXT[answer.refusalReason]}（${answer.refusalReason}）` : ''"
          />
        </div>
        <p
          v-else
          class="answer"
          data-test="answer"
        >
          <template
            v-for="(part, i) in parts"
            :key="i"
          >
            <span v-if="'text' in part">{{ part.text }}</span>
            <a
              v-else
              class="cite"
              href="#"
              :data-test="`cite-${part.cite}`"
              @click.prevent="openNumber(part.cite)"
            >[{{ part.cite }}]</a>
          </template>
        </p>
      </el-card>

      <template v-if="answer.answered && sources.length > 0">
        <p
          v-if="sources.length > 1"
          class="muted"
          data-test="side-by-side"
        >
          答案引用了 {{ sources.length }} 份文档，按来源并列；它们说法不同时各自引用、不拒答。
        </p>
        <el-row :gutter="12">
          <el-col
            v-for="s in sources"
            :key="`${s.docId}:v${s.version}`"
            :span="24 / Math.min(sources.length, 3)"
            data-test="source"
          >
            <el-card
              shadow="never"
              class="card"
            >
              <template #header>
                <div class="source-title">
                  {{ s.title }}
                </div>
                <code class="muted">{{ s.docId }}:v{{ s.version }}</code>
              </template>
              <div
                v-for="c in s.citations"
                :key="c.number"
                class="citation"
                data-test="citation"
              >
                <div class="citation-head">
                  <b>[{{ c.number }}]</b> {{ c.section }}
                  <el-tag
                    size="small"
                    :type="c.verification === 'VERIFIED' ? 'success' : 'warning'"
                  >
                    {{ c.verification === 'VERIFIED' ? '已核验' : '未上链' }}
                  </el-tag>
                </div>
                <blockquote>{{ c.text }}</blockquote>
                <el-button
                  size="small"
                  link
                  type="primary"
                  data-test="open-original"
                  @click="openOriginal(c)"
                >
                  查看原文（第 {{ c.startOffset }}–{{ c.endOffset }} 字）
                </el-button>
              </div>
            </el-card>
          </el-col>
        </el-row>
      </template>

      <el-collapse
        :model-value="debugOpen"
        class="card"
        data-test="debug"
        @update:model-value="(v: string[] | string) => onDebugToggle(Array.isArray(v) ? v : [v])"
      >
        <el-collapse-item
          name="debug"
          title="检索调试：每个片段在向量路、BM25 路的名次与重排分（另调一次检索）"
        >
          <div
            v-if="debugLoading"
            class="muted"
          >
            检索中…
          </div>
          <div
            v-else-if="debugProblem"
            class="error"
          >
            {{ describeProblem(debugProblem) }}
          </div>
          <template v-else-if="debug">
            <p
              class="muted"
              data-test="debug-summary"
            >
              向量路 {{ debug.debug?.vector.length ?? 0 }} 个候选，BM25 路 {{ debug.debug?.keyword.length ?? 0 }} 个，
              RRF 融合后 {{ debug.debug?.fused.length ?? 0 }} 个，重排 {{ debug.debug?.reranked.length ?? 0 }} 个；
              {{ debug.reranked ? '按重排分排序' : '未重排，按 RRF 排序' }}<span v-if="debug.staleDropped">，丢弃旧版本片段 {{ debug.staleDropped }} 个</span>。
            </p>
            <el-table
              :data="debug.hits"
              size="small"
              data-test="debug-hits"
            >
              <el-table-column
                prop="rank"
                label="名次"
                width="60"
              />
              <el-table-column
                label="片段"
                min-width="260"
              >
                <template #default="{ row }">
                  {{ chunkLabel(row.chunkId) }}
                  <div class="muted">
                    {{ row.docId }}:v{{ row.version }}
                  </div>
                </template>
              </el-table-column>
              <el-table-column
                label="向量名次"
                width="80"
              >
                <template #default="{ row }">
                  {{ row.vectorRank ?? '—' }}
                </template>
              </el-table-column>
              <el-table-column
                label="BM25 名次"
                width="90"
              >
                <template #default="{ row }">
                  {{ row.keywordRank ?? '—' }}
                </template>
              </el-table-column>
              <el-table-column
                label="RRF"
                width="80"
              >
                <template #default="{ row }">
                  {{ score(row.rrfScore, 4) }}
                </template>
              </el-table-column>
              <el-table-column
                label="片段重排"
                width="80"
              >
                <template #default="{ row }">
                  {{ score(row.rerankScore) }}
                </template>
              </el-table-column>
              <el-table-column
                label="文档重排"
                width="80"
              >
                <template #default="{ row }">
                  {{ score(row.documentScore) }}
                </template>
              </el-table-column>
            </el-table>
          </template>
        </el-collapse-item>
      </el-collapse>
    </template>

    <el-drawer
      v-model="viewerOpen"
      size="50%"
      :title="viewer ? `${viewer.citation.title}（${viewer.citation.docId}:v${viewer.citation.version}）` : ''"
      @opened="scrollToPassage"
    >
      <template v-if="viewer">
        <div class="viewer-bar">
          <el-button
            size="small"
            data-test="verify-original"
            :loading="verifying"
            @click="verifyOriginal"
          >
            核验原文
          </el-button>
          <template v-if="verification">
            <el-tag
              v-if="isVerification(verification)"
              data-test="verification"
              :type="verification.status === 'MATCH' ? 'success' : 'danger'"
              :title="`对象存储 ${verification.storedHash ?? '—'}\n链上 ${verification.onChainHash ?? '—'}`"
            >
              {{ VERIFY_TEXT[verification.status] }}
            </el-tag>
            <span
              v-else
              class="error"
            >{{ describeProblem(verification) }}</span>
          </template>
          <span class="muted">引用时原文哈希 {{ short(viewer.citation.contentHash) }}</span>
        </div>
        <el-alert
          v-if="viewer.problem"
          type="error"
          :closable="false"
          :title="describeProblem(viewer.problem)"
        />
        <div
          v-else-if="viewer.original === null"
          class="muted"
        >
          读取原文…
        </div>
        <template v-else-if="located">
          <el-alert
            v-if="!located.exact"
            data-test="passage-moved"
            type="error"
            :closable="false"
            title="原文在这个位置已不是被引用的文字：原文在回答之后被改过"
          />
          <pre
            class="original"
            data-test="original"
          >{{ located.before }}<mark data-test="passage">{{ located.passage }}</mark>{{ located.after }}</pre>
        </template>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped>
.muted { color: #909399; }
.card { margin: 16px 0; }
.warning { margin-top: 12px; }
.ask-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.tag { margin-left: 8px; }
.answer { font-size: 15px; line-height: 1.9; white-space: pre-wrap; margin: 0; }
.cite { color: #409eff; text-decoration: none; font-size: 12px; vertical-align: super; padding: 0 1px; }
.source-title { font-weight: 600; }
.citation + .citation { margin-top: 12px; padding-top: 12px; border-top: 1px dotted #dcdfe6; }
.citation-head { display: flex; align-items: center; gap: 6px; }
blockquote { margin: 6px 0; padding: 6px 10px; border-left: 3px solid #dcdfe6; background: #fafafa; font-size: 13px; white-space: pre-wrap; }
.viewer-bar { display: flex; align-items: center; gap: 8px; padding: 4px 0 12px; position: sticky; top: 0; background: #fff; z-index: 1; }
.original { white-space: pre-wrap; font-family: inherit; font-size: 13px; line-height: 1.8; padding-bottom: 40vh; }
mark { background: #fdf6b2; padding: 2px 0; }
.error { color: #f56c6c; font-size: 12px; }
code { font-size: 11px; }
</style>
