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
        <select v-model="windowSize" class="hist-select" aria-label="历史窗口">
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
        <span class="hist-swatch hist-swatch-delivered" :class="s.platform"></span>
        <span class="hist-swatch hist-swatch-pending" :class="s.platform"></span>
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
        <!-- 四条刻度线：没有中间参照时，一眼看不出一根柱是 30 还是 120 -->
        <line
          v-for="t in ticks"
          :key="t"
          class="hist-grid"
          :class="{ 'hist-base': t === 0 }"
          :x1="LEFT"
          :x2="LEFT + plotWidth"
          :y1="yOf(t)"
          :y2="yOf(t)"
        />
        <text
          v-for="t in ticks"
          :key="`label-${t}`"
          class="hist-axis"
          :x="LEFT - 6"
          :y="yOf(t) + 3"
          text-anchor="end"
        >{{ t }}</text>

        <g v-for="(day, i) in days" :key="day.day">
          <g v-for="(s, si) in series" :key="s.platform">
            <template v-if="!hidden[s.platform] && pointAt(s, day.day)">
              <rect
                class="hist-bar hist-bar-pending"
                :class="[s.platform, { 'hist-bar-last': day.offset === 0 }]"
                :x="xOf(i, si)"
                :y="yOf(pointAt(s, day.day)!.evaluated)"
                :width="BAR"
                :height="barHeight(pointAt(s, day.day)!.evaluated)"
              >
                <title>{{ tip(s, day, pointAt(s, day.day)!) }}</title>
              </rect>
              <rect
                class="hist-bar hist-bar-delivered"
                :class="[s.platform, { 'hist-bar-last': day.offset === 0 }]"
                :x="xOf(i, si)"
                :y="yOf(pointAt(s, day.day)!.delivered)"
                :width="BAR"
                :height="barHeight(pointAt(s, day.day)!.delivered)"
              >
                <title>{{ tip(s, day, pointAt(s, day.day)!) }}</title>
              </rect>
            </template>
          </g>
          <!-- 日期标在槽中线上；90 天 / 全部时每 5 天一个标，避免挤成一片 -->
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

const labelEvery = computed(() => windowSize.value === '90' || windowSize.value === 'all' ? 5 : 1)

function pointAt(s: PlatformSeries, day: string): CounterPoint | undefined {
  return s.points.find((p) => p.day === day)
}

const HEIGHT = 168
const LEFT = 40
const RIGHT = 12
const TOP = 12
const BASE = HEIGHT - 30
const BAR = 16
const SLOT = 38
const plotWidth = computed(() => Math.max(1, days.value.length * SLOT))
const width = computed(() => LEFT + plotWidth.value + RIGHT)

const maxValue = computed(() => {
  const values = days.value.flatMap((d) =>
    series.value.filter((s) => !hidden[s.platform]).map((s) => pointAt(s, d.day)?.evaluated || 0))
  return Math.max(1, ...values)
})

/** 刻度取 max 的四等分：刻度线落在能读的整数上，不必写精确值 */
const ticks = computed(() => {
  const step = Math.max(1, Math.ceil(maxValue.value / 4))
  const out: number[] = []
  for (let v = 0; v <= maxValue.value; v += step) out.push(v)
  return out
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
  return LEFT + dayIndex * SLOT + platformIndex * (BAR + 4)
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
  gap: 18px;
  margin-top: 12px;
}

.hist-legend-item {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  border: 1px solid var(--line);
  border-radius: 999px;
  background: var(--surface);
  padding: 3px 10px;
  font: inherit;
  font-size: 12px;
  color: var(--ink-2);
  cursor: pointer;
}

.hist-legend-item:hover {
  border-color: var(--line-strong);
}

.hist-legend-item.off {
  color: var(--muted);
  background: var(--surface-2);
}

.hist-legend-item.off .hist-swatch {
  opacity: 0.3;
}

.hist-swatch {
  width: 9px;
  height: 9px;
  border-radius: 2px;
}

/* 图例里两个小方块合起来就是一根柱：深色主动投递压在浅色未投递上。
   平台靠色相区分（棕 / 绿），段靠深浅区分——四种组合各自有明确身份 */
.hist-swatch-delivered.boss {
  background: #8a5a2b;
}

.hist-swatch-pending.boss {
  background: #ddc8ae;
}

.hist-swatch-delivered.zhaopin {
  background: #3d7a57;
}

.hist-swatch-pending.zhaopin {
  background: #bcd4c4;
}

.hist-scroll {
  margin-top: 10px;
  overflow-x: auto;
  overflow-y: hidden;
  padding-bottom: 4px;
}

.hist-svg {
  display: block;
}

.hist-grid {
  stroke: var(--line);
  stroke-width: 1;
  vector-effect: non-scaling-stroke;
}

.hist-grid.hist-base {
  stroke: var(--line-strong);
}

.hist-axis,
.hist-day {
  fill: var(--muted);
  font-size: 10px;
}

.hist-bar {
  stroke: none;
}

/* 未投递用实色而非透明度：原来 55% 透明叠在米色底上，浅到几乎看不见 */
.hist-bar-pending {
  stroke-width: 0.5;
  vector-effect: non-scaling-stroke;
}

.hist-bar-pending.boss {
  fill: #ddc8ae;
  stroke: #c9b193;
}

.hist-bar-pending.zhaopin {
  fill: #bcd4c4;
  stroke: #a5c2af;
}

/* 主动投递压在上方段的前面，深色不透明，任何比例都看得见 */
.hist-bar-delivered.boss {
  fill: #8a5a2b;
}

.hist-bar-delivered.zhaopin {
  fill: #3d7a57;
}

.hist-bar-last {
  stroke: var(--ink-2);
  stroke-width: 0.75;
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
