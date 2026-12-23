<script setup lang="ts">
import { computed, ref } from 'vue'
import {
  admin, amount, hitRate, lastDays, MAX_DAYS, percent, rangeDays, sumCache, type CacheReport, type UsageReport,
} from '../../api/admin'
import { useApi } from '../../api/client'
import { describeProblem, toProblem, type ApiProblem } from '../../api/problem'

const api = useApi()

const range = ref<[string, string] | null>(lastDays(7))
const caller = ref('')
const usage = ref<UsageReport | null>(null)
const cache = ref<CacheReport | null>(null)
const loading = ref(false)
const problem = ref<ApiProblem | null>(null)

const rangeError = computed(() => {
  if (!range.value) return '请选择日期范围'
  return rangeDays(...range.value) > MAX_DAYS ? `一次最多查 ${MAX_DAYS} 天` : null
})
const callers = computed(() => [...new Set([
  ...(usage.value?.items ?? []).map((i) => i.callerId),
  ...(cache.value?.items ?? []).map((i) => i.callerId),
])].sort())
const shown = (item: { callerId: string }) => caller.value === '' || item.callerId === caller.value
/** Newest day first; the server sends the oldest first. */
const usageRows = computed(() => (usage.value?.items ?? []).filter(shown)
  .sort((a, b) => b.date.localeCompare(a.date)))
const cacheRows = computed(() => (cache.value?.items ?? []).filter(shown))
const cacheTotal = computed(() => sumCache(cacheRows.value))

/** Bumped by every query, so a slow answer to an older one is dropped (as on the other pages). */
let view = 0

async function load() {
  if (!range.value || rangeError.value) return
  const v = ++view
  const [from, to] = range.value
  loading.value = true
  problem.value = null
  try {
    const [u, c] = await Promise.all([admin.usage(api, from, to), admin.cache(api, from, to)])
    if (v !== view) return
    usage.value = u
    cache.value = c
    if (!callers.value.includes(caller.value)) caller.value = ''
  } catch (e) {
    if (v !== view) return
    usage.value = null
    cache.value = null
    problem.value = toProblem(e)
  } finally {
    if (v === view) loading.value = false
  }
}

const count = (value: number) => value.toLocaleString('zh-CN')
const countCell = (_row: unknown, _column: unknown, value: number) => count(value)

void load()
</script>

<template>
  <div v-loading="loading">
    <el-form
      inline
      @submit.prevent="load"
    >
      <el-form-item
        label="日期（UTC）"
        :error="rangeError ?? ''"
      >
        <el-date-picker
          v-model="range"
          type="daterange"
          value-format="YYYY-MM-DD"
          start-placeholder="开始"
          end-placeholder="结束"
          range-separator="至"
          data-test="range"
        />
      </el-form-item>
      <el-form-item label="调用方">
        <el-select
          v-model="caller"
          :empty-values="[null, undefined]"
          style="width: 180px"
          data-test="caller"
        >
          <el-option
            label="全部"
            value=""
          />
          <el-option
            v-for="id in callers"
            :key="id"
            :label="id"
            :value="id"
          />
        </el-select>
      </el-form-item>
      <el-form-item>
        <el-button
          type="primary"
          native-type="submit"
          data-test="load-usage"
          :disabled="rangeError !== null"
        >
          查询
        </el-button>
      </el-form-item>
    </el-form>

    <el-alert
      v-if="problem"
      data-test="problem"
      type="error"
      :closable="false"
      :title="describeProblem(problem)"
      :description="problem.detail"
    />

    <template v-if="usage && cache">
      <section>
        <h3>计费用量</h3>
        <p
          class="muted"
          data-test="totals"
        >
          <template v-if="usage.totals.length > 0">
            全部调用方合计：
            <span
              v-for="t in usage.totals"
              :key="t.currency"
              class="total"
            >
              花费 <strong>{{ amount(t.cost, t.currency) }}</strong>，缓存省下 <strong>{{ amount(t.savedCost ?? '0', t.currency) }}</strong>
              （{{ count(t.requests) }} 次请求）
            </span>
          </template>
          <template v-else>
            这段时间没有计费记录。
          </template>
        </p>
        <el-table
          :data="usageRows"
          data-test="usage-table"
          max-height="420"
          empty-text="没有记录"
        >
          <el-table-column
            prop="date"
            label="日期"
            width="110"
          />
          <el-table-column
            prop="callerId"
            label="调用方"
            min-width="110"
          />
          <el-table-column
            label="实际服务的模型"
            min-width="190"
          >
            <template #default="{ row }">
              <template v-if="row.provider">
                {{ row.provider }}/{{ row.model }}
              </template>
              <span
                v-else
                class="muted"
              >无（请求失败）</span>
            </template>
          </el-table-column>
          <el-table-column
            prop="requests"
            label="请求"
            align="right"
            width="80"
            :formatter="countCell"
          />
          <el-table-column
            label="失败"
            align="right"
            width="70"
          >
            <template #default="{ row }">
              <span :class="{ bad: row.failures > 0 }">{{ count(row.failures) }}</span>
            </template>
          </el-table-column>
          <el-table-column
            prop="promptTokens"
            label="输入 token"
            align="right"
            min-width="110"
            :formatter="countCell"
          />
          <el-table-column
            prop="completionTokens"
            label="输出 token"
            align="right"
            min-width="110"
            :formatter="countCell"
          />
          <el-table-column
            label="花费"
            align="right"
            min-width="150"
          >
            <template #default="{ row }">
              {{ amount(row.cost, row.currency) }}
              <el-tooltip
                v-if="row.priceMissingRequests + row.usageMissingRequests > 0"
                :content="`${row.priceMissingRequests} 次缺单价，${row.usageMissingRequests} 次上游没给用量，这些没有算进花费`"
              >
                <el-tag
                  type="warning"
                  size="small"
                >
                  不完整
                </el-tag>
              </el-tooltip>
            </template>
          </el-table-column>
        </el-table>
      </section>

      <section>
        <h3>缓存命中</h3>
        <p
          class="muted"
          data-test="cache-total"
        >
          命中率 <strong>{{ percent(hitRate(cacheTotal)) }}</strong>（命中 {{ count(cacheTotal.hits) }}，未命中 {{ count(cacheTotal.misses) }}），
          省下 {{ count(cacheTotal.savedTokens) }} token。命中率只算查过缓存的请求；带随机性（temperature 不为 0）等不可缓存的请求不参与。
        </p>
        <el-table
          :data="cacheRows"
          data-test="cache-table"
          max-height="420"
          empty-text="没有记录"
        >
          <el-table-column
            prop="callerId"
            label="调用方"
            min-width="110"
          />
          <el-table-column
            prop="endpoint"
            label="接口"
            width="110"
          />
          <el-table-column
            label="请求的模型"
            min-width="190"
          >
            <template #default="{ row }">
              {{ row.provider }}/{{ row.model }}
            </template>
          </el-table-column>
          <el-table-column
            label="命中率"
            align="right"
            width="90"
          >
            <template #default="{ row }">
              {{ percent(hitRate(row)) }}
            </template>
          </el-table-column>
          <el-table-column
            prop="hits"
            label="命中"
            align="right"
            width="80"
            :formatter="countCell"
          />
          <el-table-column
            prop="semanticHits"
            label="其中换说法"
            align="right"
            width="100"
            :formatter="countCell"
          />
          <el-table-column
            prop="misses"
            label="未命中"
            align="right"
            width="80"
            :formatter="countCell"
          />
          <el-table-column
            prop="skipped"
            label="不可缓存"
            align="right"
            width="90"
            :formatter="countCell"
          />
          <el-table-column
            prop="bypassed"
            label="主动绕过"
            align="right"
            width="90"
            :formatter="countCell"
          />
          <el-table-column
            label="缓存不可用"
            align="right"
            width="100"
          >
            <template #default="{ row }">
              <span :class="{ bad: row.unavailable > 0 }">{{ count(row.unavailable + row.disabled) }}</span>
            </template>
          </el-table-column>
          <el-table-column
            prop="savedTokens"
            label="省下 token"
            align="right"
            min-width="110"
            :formatter="countCell"
          />
        </el-table>
      </section>
    </template>
  </div>
</template>

<style scoped>
.muted { color: #909399; }
.muted strong { color: #303133; }
.total + .total::before { content: '；'; }
.bad { color: #f56c6c; font-weight: 600; }
section + section { margin-top: 28px; }
h3 { margin: 12px 0 4px; }
</style>
