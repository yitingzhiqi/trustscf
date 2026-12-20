<script setup lang="ts">
import { computed, ref } from 'vue'
import { COLD_CHAIN_MAX_C, COLD_CHAIN_MIN_C, type BatchWindow } from '../api/iot'

/**
 * Temperature per anchored window: the average as a line, min..max as a band, and the 2-8 °C cold chain
 * range behind it. One series, so no legend; the table on the page is the accessible view of the same data.
 */
const props = defineProps<{ windows: BatchWindow[] }>()

const W = 1000
const H = 220
const PAD = { left: 40, right: 16, top: 12, bottom: 28 }
const plotW = W - PAD.left - PAD.right
const plotH = H - PAD.top - PAD.bottom

const domain = computed(() => {
  const lows = props.windows.map((w) => w.temperatureMin)
  const highs = props.windows.map((w) => w.temperatureMax)
  const lo = Math.floor(Math.min(COLD_CHAIN_MIN_C - 1, ...lows))
  const hi = Math.ceil(Math.max(COLD_CHAIN_MAX_C + 1, ...highs))
  return { lo, hi }
})

function x(i: number): number {
  const n = props.windows.length
  return PAD.left + (n <= 1 ? plotW / 2 : (i * plotW) / (n - 1))
}

function y(t: number): number {
  const { lo, hi } = domain.value
  return PAD.top + ((hi - t) * plotH) / (hi - lo)
}

const ticks = computed(() => {
  const { lo, hi } = domain.value
  const step = hi - lo > 12 ? 4 : 2
  const out: number[] = []
  for (let t = Math.ceil(lo / step) * step; t <= hi; t += step) out.push(t)
  return out
})

const avgPath = computed(() => props.windows.map((w, i) => `${i === 0 ? 'M' : 'L'}${x(i)},${y(w.temperatureAvg)}`).join(''))
const bandPath = computed(() => {
  if (props.windows.length === 0) return ''
  const top = props.windows.map((w, i) => `${i === 0 ? 'M' : 'L'}${x(i)},${y(w.temperatureMax)}`).join('')
  const bottom = [...props.windows].map((w, i) => ({ w, i })).reverse()
    .map(({ w, i }) => `L${x(i)},${y(w.temperatureMin)}`).join('')
  return `${top}${bottom}Z`
})

function time(iso: string): string {
  return iso.slice(11, 16)
}

const hover = ref<number | null>(null)
const hovered = computed(() => (hover.value === null ? null : props.windows[hover.value] ?? null))

function onMove(event: MouseEvent) {
  const svg = event.currentTarget as SVGSVGElement
  const box = svg.getBoundingClientRect()
  const px = ((event.clientX - box.left) * W) / box.width
  const n = props.windows.length
  if (n === 0) return
  const i = n === 1 ? 0 : Math.round(((px - PAD.left) * (n - 1)) / plotW)
  hover.value = Math.min(n - 1, Math.max(0, i))
}
</script>

<template>
  <div class="chart">
    <svg
      :viewBox="`0 0 ${W} ${H}`"
      role="img"
      aria-label="每个窗口的温度：平均值折线，最低到最高为色带，2 到 8 摄氏度为冷链范围"
      data-test="temperature-chart"
      @mousemove="onMove"
      @mouseleave="hover = null"
    >
      <rect
        :x="PAD.left"
        :y="y(COLD_CHAIN_MAX_C)"
        :width="plotW"
        :height="y(COLD_CHAIN_MIN_C) - y(COLD_CHAIN_MAX_C)"
        class="range"
      />
      <text
        :x="W - PAD.right - 4"
        :y="y(COLD_CHAIN_MAX_C) + 14"
        text-anchor="end"
        class="label"
      >冷链 2–8 °C</text>
      <g
        v-for="t in ticks"
        :key="t"
      >
        <line
          :x1="PAD.left"
          :x2="W - PAD.right"
          :y1="y(t)"
          :y2="y(t)"
          class="grid"
        />
        <text
          :x="PAD.left - 6"
          :y="y(t) + 4"
          text-anchor="end"
          class="axis"
        >{{ t }}</text>
      </g>
      <path
        :d="bandPath"
        class="band"
      />
      <path
        :d="avgPath"
        class="avg"
      />
      <g
        v-for="(w, i) in windows"
        :key="w.windowStart"
      >
        <circle
          v-if="w.excursionReadings > 0"
          :cx="x(i)"
          :cy="y(w.temperatureMax)"
          r="4"
          class="excursion"
        />
        <text
          v-if="windows.length <= 12 || i % Math.ceil(windows.length / 12) === 0"
          :x="x(i)"
          :y="H - 8"
          text-anchor="middle"
          class="axis"
        >{{ time(w.windowStart) }}</text>
      </g>
      <line
        v-if="hover !== null"
        :x1="x(hover)"
        :x2="x(hover)"
        :y1="PAD.top"
        :y2="PAD.top + plotH"
        class="crosshair"
      />
    </svg>
    <div
      v-if="hovered"
      class="tooltip"
      data-test="chart-tooltip"
    >
      {{ time(hovered.windowStart) }}–{{ time(hovered.windowEnd) }} UTC ·
      平均 {{ hovered.temperatureAvg.toFixed(2) }} °C · {{ hovered.temperatureMin.toFixed(2) }}..{{ hovered.temperatureMax.toFixed(2) }} °C
      · 超温读数 {{ hovered.excursionReadings }}
    </div>
  </div>
</template>

<style scoped>
.chart { position: relative; }
svg { width: 100%; height: auto; max-height: 320px; display: block; }
.range { fill: #f0f9eb; }
.grid { stroke: #ebeef5; stroke-width: 1; }
.axis, .label { font-size: 11px; fill: #606266; }
.band { fill: #409eff; fill-opacity: 0.18; }
.avg { fill: none; stroke: #337ecc; stroke-width: 2; }
.excursion { fill: #f56c6c; stroke: #fff; stroke-width: 2; }
.crosshair { stroke: #909399; stroke-dasharray: 3 3; }
.tooltip { font-size: 12px; color: #303133; background: #f5f7fa; padding: 6px 8px; margin-top: 4px; }
</style>
