<script setup lang="ts">
/**
 * 吞吐趋势折线图（V0.3.3）。
 *
 * <p>为什么手写 SVG 而不引入 ECharts：
 *   1. 项目刻意只有 11 个运行依赖，ECharts 压缩后仍约 1MB，为一个折线图不值；
 *   2. 这里只需要"按小时的柱子"这一种形状，SVG 十几个元素就能表达，且可测
 *      （DOM 里有 polyline，测试可以直接断言点数和数值，canvas 做不到）。
 *
 * <p>数据约定（与 ADR-0049 一致）：**没有采样的整点不补 0**。
 * 所以横轴是"有数据的桶"，不是连续时间轴——缺桶时直接连线，
 * 并在提示里说明"只画有采样的整点"，避免用户把断点误读成"那小时掉到 0"。
 */
import { computed } from 'vue'

const props = withDefaults(
  defineProps<{
    /** 按小时的点；bucket 是 ISO 时间，rows 是该小时处理行数 */
    points: { bucket: string; rows: number }[]
    /** 图高（px），宽度自适应 */
    height?: number
  }>(),
  { height: 120 },
)

const PAD_L = 8
const PAD_R = 8
const PAD_T = 10
const PAD_B = 18
// 用固定 viewBox 宽度 + preserveAspectRatio="none" 让图自适应容器宽度，
// 避免依赖 ResizeObserver（那会引入额外的生命周期与测试复杂度）
const VB_W = 600

const maxRows = computed(() => Math.max(1, ...props.points.map((p) => p.rows)))

/** 转成 SVG 坐标；rows 为 0 的点也照画（那小时确实跑了但没读到行，是真实数据）。 */
const coords = computed(() => {
  const n = props.points.length
  const innerW = VB_W - PAD_L - PAD_R
  const innerH = props.height - PAD_T - PAD_B
  return props.points.map((p, i) => {
    const x = n === 1 ? PAD_L + innerW / 2 : PAD_L + (innerW * i) / (n - 1)
    const ratio = p.rows / maxRows.value
    const y = PAD_T + innerH * (1 - ratio)
    return { x, y, rows: p.rows, bucket: p.bucket }
  })
})

const polyline = computed(() => coords.value.map((c) => `${c.x.toFixed(1)},${c.y.toFixed(1)}`).join(' '))

/** 面积填充路径：从折线两端垂直落到底边，视觉上更像"趋势"而不是"折线"。 */
const areaPath = computed(() => {
  if (!coords.value.length) return ''
  const baseY = props.height - PAD_B
  const first = coords.value[0]
  const last = coords.value[coords.value.length - 1]
  return `M ${first.x.toFixed(1)} ${baseY} L ${polyline.value.split(' ').join(' L ')} L ${last.x.toFixed(1)} ${baseY} Z`
})

/** 横轴标签：最多显示 4 个，避免挤成一团。 */
const xLabels = computed(() => {
  const n = coords.value.length
  if (n === 0) return []
  const step = n <= 4 ? 1 : Math.ceil(n / 4)
  return coords.value
    .filter((_, i) => i % step === 0 || i === n - 1)
    .map((c) => ({ x: c.x, text: hourLabel(c.bucket) }))
})

function hourLabel(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  const hh = String(d.getHours()).padStart(2, '0')
  return `${hh}:00`
}

function title(c: { bucket: string; rows: number }): string {
  return `${new Date(c.bucket).toLocaleString('zh-CN', { hour12: false })}：${c.rows.toLocaleString('zh-CN')} 行`
}
</script>

<template>
  <div class="spark" data-test="throughput-chart">
    <p v-if="!points.length" class="spark-empty" data-test="throughput-empty">
      这个窗口内还没有采样，暂无趋势数据。
    </p>
    <template v-else>
      <svg
        :viewBox="`0 0 ${VB_W} ${height}`"
        preserveAspectRatio="none"
        class="spark-svg"
        :style="{ height: `${height}px` }"
        role="img"
        aria-label="吞吐趋势"
      >
        <!-- 基线：让"0 行"的点有参照，不至于看不出它在地板上 -->
        <line :x1="PAD_L" :y1="height - PAD_B" :x2="VB_W - PAD_R" :y2="height - PAD_B" class="spark-axis" />
        <path :d="areaPath" class="spark-area" />
        <polyline :points="polyline" class="spark-line" data-test="throughput-line" />
        <circle
          v-for="(c, i) in coords"
          :key="i"
          :cx="c.x"
          :cy="c.y"
          r="2.5"
          class="spark-dot"
          :data-test="`throughput-dot-${i}`"
        >
          <title>{{ title(c) }}</title>
        </circle>
        <text
          v-for="(l, i) in xLabels"
          :key="`x-${i}`"
          :x="l.x"
          :y="height - 5"
          class="spark-label"
          text-anchor="middle"
        >{{ l.text }}</text>
      </svg>
      <p class="spark-hint">
        峰值 {{ maxRows.toLocaleString('zh-CN') }} 行/小时 · 只画有采样的整点（缺口不补 0）
      </p>
    </template>
  </div>
</template>

<style scoped>
.spark {
  margin-top: var(--da-space-2);
}

.spark-svg {
  display: block;
  width: 100%;
  /* 高度由 :style 绑定的 px 决定，**不能写 height:auto**：
     auto 会让浏览器按 viewBox 的固有比例（600:110）反推高度，
     容器一宽就变成 293px 高的大块，把详情页撑开（实测踩过）。 */
  overflow: visible;
}

/* 面积用主色低透明度：既有体积感，又不抢折线的视觉重量 */
.spark-area {
  fill: var(--el-color-primary-light-8);
  stroke: none;
}

.spark-line {
  fill: none;
  stroke: var(--el-color-primary);
  stroke-width: 1.5;
  /* 关键：preserveAspectRatio=none 会把描边也横向拉伸，这里显式声明非缩放描边 */
  vector-effect: non-scaling-stroke;
}

.spark-dot {
  fill: var(--el-color-primary);
  vector-effect: non-scaling-stroke;
}

.spark-axis {
  stroke: var(--da-border);
  stroke-width: 1;
  vector-effect: non-scaling-stroke;
}

.spark-label {
  fill: var(--da-text-muted);
  font-size: 10px;
}

.spark-hint,
.spark-empty {
  margin: var(--da-space-1) 0 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}
</style>
