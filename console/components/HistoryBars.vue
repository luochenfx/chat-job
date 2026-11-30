<template>
  <!--
    历史柱形图（ADR-0023）：与概览卡里的 7 日迷你折线是两张图，互不替换。
    每个日期一个槽位，槽里两个平台各一根柱；柱分两段：下段主动投递、上段未投递。
    槽位固定宽度，超出容器横向滚动 —— 不缩放，否则两周的图会被压成看不清的一条。
  -->
  <section class="hist">
    <div class="hist-head">
      <div>
        <h2 class="hist-title">每日投递趋势</h2>
        <p class="hist-sub">柱高 = 查看的岗位；深色 = 主动投递，浅色 = 查看后未投递</p>
      </div>
      <div class="hist-tools">
        <select v-model="window" class="hist-select" aria-label="历史窗口">
          <option value="7">近 7 天</option>
          <option value="30">近 30 天</option>
          <option value="90">近 90 天</option>
          <option value="all">全部</option>
        </select>
        <button class="btn" :disabled="busy" @click="refresh">刷新</button>
      </div>
    </div>

    <!-- 图例只按平台两项：点掉一个平台，它的柱变空槽，另一平台留在原来的位置 -->
    <div class="hist-legend">
      <button
        v-for="s in series"
        :key="s.platform"
        class="hist-legend-item"
        :class="{ off: hidden[s.platform] }"
        :aria-pressed="!hidden[s.platform]"
        @click="toggle(s.platform)"
      >
        <i class="hist-swatch" :style="{ background: ACCENT[s.platform] || ACCENT._default }"></i>
        {{ s.label }}
      </button>
    </div>

    <div v-if="!series.length" class="hist-empty">还没有记录</div>
    <div v-else class="hist-scroll">
      <svg
        class="hist-svg"
        :width="width"
        :height="HEIGHT"
        role="img"
        :aria-label="`每日主动投递与未投递的堆叠柱形图，共 ${days.length} 天`"
      >
        <!-- 刻度只画最必要的两根横线：这张图要回答「谁高谁低」，不是查精确值 -->
        <line class="hist-grid" :x1="LEFT" :x2="LEFT + plotWidth" :y1="yOf(maxValue)" :y2="yOf(maxValue)" />
        <line class="hist-base" :x1="LEFT" :x2="LEFT + plotWidth" :y1="BASE" :y2="BASE" />
        <text class="hist-axis" :x="LEFT - 6" :y="yOf(maxValue) + 3" text-anchor="end">{{ maxValue }}</text>
        <text class="hist-axis" :x="LEFT - 6" :y="BASE + 3" text-anchor="end">0</text>

        <g v-for="(day, i) in days" :key="day.day">
          <g v-for="(s, si) in series" :key="s.platform">
            <template v-if="!hidden[s.platform] && pointAt(s, day.day)">
              <rect
                class="hist-bar"
                :class="{ 'hist-bar-last': day.offset === 0 }"
                :x="xOf(i, si)"
                :y="yOf(pending(pointAt(s, day.day)!))"
                :width="BAR"
                :height="barHeight(pending(pointAt(s, day.day)!))"
                :fill="shade(ACCENT[s.platform] || ACCENT._default)"
              >
                <title>{{ tip(s, day, pointAt(s, day.day)!) }}</title>
              </rect>
              <rect
                class="hist-bar"
                :class="{ 'hist-bar-last': day.offset === 0 }"
                :x="xOf(i, si)"
                :y="yOf(pointAt(s, day.day)!.delivered)"
                :width="BAR"
                :height="barHeight(pointAt(s, day.day)!.delivered)"
                :fill="ACCENT[s.platform] || ACCENT._default"
              >
                <title>{{ tip(s, day, pointAt(s, day.day)!) }}</title>
              </rect>
            </template>
          </g>
          <!-- 日期标在槽中线上；90 天时每 7 天一个标，避免挤成一片 -->
          <text
            v-if="day.offset === 0 || day.offset % labelEvery === 0"
            class="hist-day"
            :x="xOf(i, 0) + BAR"
            :y="HEIGHT - 5"
            text-anchor="middle"
          >{{ day.day.slice(5) }}</text>
        </g>
      </svg>
    </div>
    <p class="hist-note">「未投递」= 查看的岗位 − 主动投递，含判定不投、投递失败与演练跳过；没有记录的日子留空，不补 0。</p>
  </section>
</template>

<script setup lang="ts">
/**
 * 历史柱形图的读数是 /system/history 一次下发的全量点（ADR-0023）：
 * 7 / 30 / 90 / 全部只是客户端切片，切窗口不重新请求，也不改概览卡 5 秒轮询的那一份。
 *
 * <p>不复用 7 日折线的数据：那边固定 7 天、按 offset 摆点，这里要按日期对齐两个平台，
 * 还要支持窗口切换。两份数据的 SQL 区间不同，读口径（缺行不补 0、偏移由后端算）相同。
 */
interface CounterPoint {
  day: string
  offset: number
  delivered: number
  evaluated: number
}
interface PlatformSeries {
  platform: string
  label: string
  points: CounterPoint[]
}
interface DaySlot {
  day: string
  offset: number
}

const { call } = useApi()
const { data, busy, refresh } = usePolledData(
  () => call<{ platforms: PlatformSeries[] }>('/system/history'),
  0
)

const series = computed<PlatformSeries[]>(() => data.value?.platforms || [])
const hidden = ref<Record<string, boolean>>({})

function toggle(platform: string) {
  hidden.value = { ...hidden.value, [platform]: !hidden.value[platform] }
}

const windowSize = ref<'7' | '30' | '90' | 'all'>('all')

/** 横轴用日期并集：某平台那天没有行，它的柱就是空槽，另一平台的柱不动 */
const days = computed<DaySlot[]>(() => {
  const map = new Map<string, number>()
  for (const s of series.value) {
    for (const p of s.points) {
      map.set(p.day, Math.min(map.get(p.day) ?? p.offset, p.offset))
    }
  }
  const max = windowSize.value === 'all' ? Infinity : Number(windowSize.value) - 1
  return [...map.entries()]
    .filter(([, offset]) => offset <= max)
    .map(([day, offset]) => ({ day, offset }))
    .sort((a, b) => a.day.localeCompare(b.day))
})

const labelEvery = computed(() => windowSize.value === '90' || windowSize.value === 'all' ? 7 : 1)

function pointAt(s: PlatformSeries, day: string): CounterPoint | undefined {
  return s.points.find((p) => p.day === day)
}

const HEIGHT = 148
const LEFT = 34
const RIGHT = 8
const TOP = 10
const BASE = HEIGHT - 24
const BAR = 9
const SLOT = 24
const plotWidth = computed(() => Math.max(1, days.value.length * SLOT))
const width = computed(() => LEFT + plotWidth.value + RIGHT)

const maxValue = computed(() => {
  const values = days.value.flatMap((d) =>
    series.value.filter((s) => !hidden[s.platform]).map((s) => pointAt(s, d.day)?.evaluated || 0))
  return Math.max(1, ...values)
})

function yOf(value: number) {
  return BASE - (value / maxValue.value) * (BASE - TOP)
}

function barHeight(value: number) {
  return Math.max(0, BASE - yOf(value))
}

function pending(p: CounterPoint) {
  return Math.max(0, p.evaluated - p.delivered)
}

function xOf(dayIndex: number, platformIndex: number) {
  return LEFT + dayIndex * SLOT + platformIndex * (BAR + 2)
}

/** 深色 = 主动投递，浅色 = 未投递；平台靠柱位置与图例色块区分，不靠第二种色相 */
const ACCENT: Record<string, string> = {
  boss: '#8a5a2b',
  zhaopin: '#3d7a57',
  _default: '#6b5b8a'
}

function shade(hex: string) {
  return hex + '55'
}

function tip(s: PlatformSeries, d: DaySlot, p: CounterPoint) {
  return `${d.day} · ${s.label}\n主动投递 ${p.delivered}\n未投递 ${pending(p)}（查看后未主动投递，含判定不投与投递失败）\n查看岗位 ${p.evaluated}`
}
</script>

<style scoped>
.hist {
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  padding: 16px 20px;
  margin-top: var(--gap);
}

.hist-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 16px;
}

.hist-title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
}

.hist-sub {
  margin: 2px 0 0;
  font-size: 12px;
  color: var(--muted);
}

.hist-tools {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}

.hist-select {
  height: 30px;
  padding: 0 8px;
  border: 1px solid var(--line-strong);
  border-radius: var(--radius);
  background: var(--surface);
  color: var(--ink);
  font: inherit;
  font-size: 12.5px;
}

.hist-legend {
  display: flex;
  gap: 14px;
  margin-top: 10px;
}

.hist-legend-item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: 0;
  background: none;
  padding: 0;
  font: inherit;
  font-size: 12.5px;
  color: var(--ink-2);
  cursor: pointer;
}

.hist-legend-item.off {
  color: var(--muted);
  text-decoration: line-through;
}

.hist-swatch {
  width: 10px;
  height: 10px;
  border-radius: 2px;
}

.hist-scroll {
  margin-top: 8px;
  overflow-x: auto;
  overflow-y: hidden;
}

.hist-svg {
  display: block;
}

.hist-grid,
.hist-base {
  stroke: var(--line);
  stroke-width: 1;
  vector-effect: non-scaling-stroke;
}

.hist-base {
  stroke: var(--line-strong);
}

.hist-axis,
.hist-day {
  fill: var(--muted);
  font-size: 9px;
}

.hist-bar {
  stroke: none;
}

.hist-bar-last {
  stroke: var(--ink-2);
  stroke-width: 0.5;
  vector-effect: non-scaling-stroke;
}

.hist-empty {
  height: 100px;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 12.5px;
  color: var(--muted);
}

.hist-note {
  margin: 6px 0 0;
  font-size: 11.5px;
  color: var(--muted);
}
</style>
