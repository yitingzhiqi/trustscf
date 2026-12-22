<script setup lang="ts">
import { ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  admin, adviceFor, PAGE_SIZE, type FailedMessage, type FailedMessageDetail, type MessageSource,
} from '../../api/admin'
import { useApi } from '../../api/client'
import { describeProblem, toProblem, type ApiProblem } from '../../api/problem'

const SOURCES: MessageSource[] = ['ledger', 'scf-core']

const api = useApi()

const messages = ref<FailedMessage[]>([])
const loading = ref(false)
/** Each service answers for itself: one being down must not hide the other's messages. */
const problems = ref<{ source: MessageSource, problem: ApiProblem }[]>([])
/** Sources whose last page was full, so there may be more. */
const more = ref<MessageSource[]>([])
const busy = ref<string | null>(null)
const detail = ref<FailedMessageDetail | null>(null)
const actionProblem = ref<ApiProblem | null>(null)

const keyOf = (m: Pick<FailedMessage, 'source' | 'id'>) => `${m.source}:${m.id}`

/** Bumped by every reload, so an answer to an older one is dropped. */
let view = 0

async function loadPages(sources: MessageSource[], append: boolean) {
  const v = ++view
  loading.value = true
  const last = (source: MessageSource) => messages.value.filter((m) => m.source === source).at(-1)?.id
  const pages = await Promise.all(sources.map(async (source) => {
    try {
      return { source, page: await admin.messages(api, source, append ? last(source) : undefined), problem: null }
    } catch (e) {
      return { source, page: [], problem: toProblem(e) }
    }
  }))
  if (v !== view) return
  const loaded = append ? [...messages.value, ...pages.flatMap((p) => p.page)] : pages.flatMap((p) => p.page)
  messages.value = SOURCES.flatMap((source) => loaded.filter((m) => m.source === source))
  problems.value = pages.flatMap((p) => (p.problem ? [{ source: p.source, problem: p.problem }] : []))
  // A page that failed to load can be asked for again.
  more.value = pages.filter((p) => p.page.length === PAGE_SIZE || (append && p.problem)).map((p) => p.source)
  loading.value = false
}

const reload = () => loadPages(SOURCES, false)

async function open(m: FailedMessage) {
  busy.value = keyOf(m)
  actionProblem.value = null
  try {
    detail.value = await admin.message(api, m)
  } catch (e) {
    actionProblem.value = toProblem(e)
  } finally {
    busy.value = null
  }
}

async function act(m: FailedMessage, call: () => Promise<FailedMessageDetail>, done: (after: FailedMessage) => string) {
  busy.value = keyOf(m)
  actionProblem.value = null
  try {
    const after = await call()
    if (detail.value && keyOf(detail.value.message) === keyOf(m)) detail.value = after
    const stillOpen = after.message.status === 'FAILED' || after.message.status === 'DEAD'
    ElMessage({ type: stillOpen ? 'warning' : 'success', message: done(after.message) })
  } catch (e) {
    actionProblem.value = toProblem(e)
  } finally {
    busy.value = null
  }
  // Whatever the answer was, someone else may have handled it meanwhile: show what is there now.
  await reload()
}

const replay = (m: FailedMessage) => act(m, () => admin.replay(api, m), (after) => {
  if (after.status === 'SUCCEEDED') return `消息 ${m.id} 重放成功，已上链`
  if (after.status === 'PENDING') return `消息 ${m.id} 已放回队列，稍后刷新看结果`
  return `消息 ${m.id} 重放后仍是 ${after.status}（${after.errorCode ?? '无错误码'}），原因还没解决`
})

async function discard(m: FailedMessage) {
  let reason: string
  try {
    const answer = await ElMessageBox.prompt(
      '丢弃不能撤销：这条消息永远不会再发送。丢弃状态变更后，排在它后面的变更会继续执行，可能因此失败。',
      `丢弃 ${m.source} 消息 ${m.id}`,
      {
        type: 'warning',
        confirmButtonText: '确认丢弃',
        cancelButtonText: '取消',
        inputPlaceholder: '原因（必填，会写进操作记录）',
        inputValidator: (value: string) => {
          const length = (value ?? '').trim().length
          return (length > 0 && length <= 200) || '请填写原因，最多 200 字'
        },
      },
    )
    reason = answer.value.trim()
  } catch {
    return
  }
  await act(m, () => admin.discard(api, m, reason), () => `消息 ${m.id} 已丢弃`)
}

const time = (iso: string) => iso.slice(0, 19).replace('T', ' ')
const change = (m: FailedMessage) => (m.kind === 'ANCHOR' ? `存证 ${m.hash?.slice(0, 12) ?? ''}…` : `${m.from} → ${m.to}`)

void reload()
</script>

<template>
  <div v-loading="loading">
    <p class="muted">
      自动重试停下来、要人处理的上链消息。重放沿用原来的幂等键，最多上链一次；丢弃要写原因，不能撤销。每次操作都会记下是谁做的。
    </p>
    <el-button
      data-test="reload"
      @click="reload"
    >
      刷新
    </el-button>

    <el-alert
      v-for="p in problems"
      :key="p.source"
      data-test="problem"
      type="error"
      :closable="false"
      :title="`${p.source}：${describeProblem(p.problem)}`"
      class="alert"
    />
    <el-alert
      v-if="actionProblem"
      data-test="action-problem"
      type="error"
      :title="describeProblem(actionProblem)"
      :description="actionProblem.detail"
      class="alert"
      @close="actionProblem = null"
    />

    <el-table
      :data="messages"
      :row-key="keyOf"
      data-test="messages-table"
      :empty-text="problems.length > 0 ? '没有读到消息' : '没有等待处理的失败消息'"
      class="messages"
    >
      <el-table-column
        prop="source"
        label="服务"
        width="90"
      />
      <el-table-column
        prop="id"
        label="编号"
        width="110"
      />
      <el-table-column
        label="业务键与内容"
        min-width="230"
      >
        <template #default="{ row }">
          <code>{{ row.businessKey }}</code>
          <div class="muted">
            {{ change(row) }}
          </div>
        </template>
      </el-table-column>
      <el-table-column
        label="状态"
        min-width="210"
      >
        <template #default="{ row }">
          <el-tag
            :type="row.status === 'DEAD' ? 'danger' : 'warning'"
            size="small"
          >
            {{ row.status }}
          </el-tag>
          <span class="muted"> 试过 {{ row.attempts }} 次</span>
          <div><code>{{ row.errorCode }}</code></div>
        </template>
      </el-table-column>
      <el-table-column
        label="建议"
        min-width="220"
      >
        <template #default="{ row }">
          {{ adviceFor(row) }}
        </template>
      </el-table-column>
      <el-table-column
        label="产生时间（UTC）"
        width="165"
      >
        <template #default="{ row }">
          {{ time(row.createdAt) }}
        </template>
      </el-table-column>
      <el-table-column
        label="操作"
        width="190"
      >
        <template #default="{ row }">
          <el-button
            link
            type="primary"
            data-test="detail"
            :disabled="busy !== null"
            @click="open(row)"
          >
            详情
          </el-button>
          <el-button
            link
            type="primary"
            data-test="replay"
            :disabled="busy !== null"
            @click="replay(row)"
          >
            重放
          </el-button>
          <el-button
            link
            type="danger"
            data-test="discard"
            :disabled="busy !== null"
            @click="discard(row)"
          >
            丢弃
          </el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-button
      v-if="more.length > 0"
      data-test="more"
      class="alert"
      @click="loadPages(more, true)"
    >
      加载更多
    </el-button>

    <el-drawer
      :model-value="detail !== null"
      :title="detail ? `${detail.message.source} 消息 ${detail.message.id}` : ''"
      size="480px"
      @close="detail = null"
    >
      <div
        v-if="detail"
        data-test="message-detail"
      >
        <el-descriptions
          :column="1"
          border
        >
          <el-descriptions-item label="业务键">
            <code>{{ detail.message.businessKey }}</code>
          </el-descriptions-item>
          <el-descriptions-item label="内容">
            {{ change(detail.message) }}
          </el-descriptions-item>
          <el-descriptions-item label="状态">
            {{ detail.message.status }}
          </el-descriptions-item>
          <el-descriptions-item label="最后一次错误">
            {{ detail.lastError ?? '无' }}
          </el-descriptions-item>
        </el-descriptions>
        <h4>处理记录</h4>
        <p
          v-if="detail.actions.length === 0"
          class="muted"
        >
          还没有人处理过。
        </p>
        <el-timeline v-else>
          <el-timeline-item
            v-for="a in detail.actions"
            :key="`${a.createdAt}${a.action}`"
            :timestamp="`${time(a.createdAt)} UTC`"
          >
            {{ a.operatorId }} {{ a.action === 'REPLAY' ? '重放' : '丢弃' }}，操作前 {{ a.fromStatus }}
            <div
              v-if="a.reason"
              class="muted"
            >
              原因：{{ a.reason }}
            </div>
          </el-timeline-item>
        </el-timeline>
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.muted { color: #909399; }
.alert { margin-top: 12px; }
.messages { margin-top: 12px; }
code { font-size: 12px; word-break: break-all; }
</style>
