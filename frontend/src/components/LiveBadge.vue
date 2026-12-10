<script setup lang="ts">
import { computed } from 'vue'
import { formatInterval } from '@/composables/useAutoRefresh'

/**
 * 「自动刷新」状态徽标（V0.4）。
 *
 * <p>它同时回答三个问题，缺一个就会误导人：
 * 1. **页面多久自己刷一次**（自动 10s）；暂停了要说"已暂停"，而不是继续显示 10s；
 * 2. **上一次拿到数据是什么时候**（更新 12:35:32）；
 * 3. **刷新是不是在失败**（实时已降级）——否则用户看到的数字可能已经停更。
 *
 * <p>为什么不做成"转圈图标"：运维看的是"数据新不新"，不是一个动画。
 * 时间戳是唯一可信的证据，所以它必须常驻可见，且用 `HH:mm:ss` 而不是相对时间
 * （相对时间要自己 tick，反而更贵）。
 */
const props = withDefaults(defineProps<{
  /** 最近一次成功刷新时间；还没刷过为 null */
  lastUpdatedAt?: Date | null
  /** 正常刷新间隔（毫秒） */
  intervalMs?: number
  /** 用户手动暂停 */
  paused?: boolean
  /** 连续失败，已降级 */
  degraded?: boolean
  /** 因页面不可见而暂停（不显示"暂停"，避免与用户操作混淆） */
  suspended?: boolean
}>(), {
  lastUpdatedAt: null,
  intervalMs: 0,
  paused: false,
  degraded: false,
  suspended: false,
})

const emit = defineEmits<{ toggle: [] }>()

function two(value: number): string {
  return String(value).padStart(2, '0')
}

const timeText = computed(() => {
  const at = props.lastUpdatedAt
  if (!at) return ''
  return `${two(at.getHours())}:${two(at.getMinutes())}:${two(at.getSeconds())}`
})

const intervalText = computed(() => (props.intervalMs > 0 ? formatInterval(props.intervalMs) : ''))

/** 只在"自动刷新真的在工作"时才转：暂停/降级/隐藏都不该假装在跑。 */
const spinning = computed(
  () => !props.paused && !props.degraded && !props.suspended && Boolean(intervalText.value),
)

const label = computed(() => {
  if (props.paused) return '自动刷新已暂停'
  if (props.degraded) return '实时已降级'
  if (props.suspended) return '页面在后台'
  return intervalText.value ? `自动 ${intervalText.value}` : '自动刷新'
})

const title = computed(() => {
  if (props.paused) return '自动刷新已暂停，点击恢复'
  if (props.degraded) return '连续刷新失败，正在按退避节奏重试；数据可能不是最新的'
  return '点击暂停自动刷新'
})

/** 悬停提示与按钮 title 同义：长文案在 title 里，短提示贴在药丸上方（不占位、不推动布局）。 */
const hoverHint = computed(() => (props.paused ? '点击恢复自动刷新' : '点击暂停自动刷新'))
</script>

<template>
  <span
    class="live-badge"
    :class="{ 'is-paused': paused, 'is-degraded': degraded, 'is-suspended': suspended }"
    data-test="live-badge"
  >
    <!-- 实时点：正常运行时用琥珀实时点（带脉冲），暂停/降级/后台各自换语义色 -->
    <span
      class="dot da-dot"
      :class="{ 'is-spinning': spinning, 'da-dot--live': spinning, 'da-dot--warn': degraded && !paused, 'is-idle': !spinning && !degraded }"
      aria-hidden="true"
    />
    <span class="label" data-test="live-badge-label">{{ label }}</span>
    <span v-if="timeText" class="time" data-test="live-badge-time">更新 {{ timeText }}</span>
    <button
      type="button"
      class="toggle"
      :title="title"
      :aria-pressed="paused"
      data-test="live-badge-toggle"
      @click="emit('toggle')"
    >
      {{ paused ? '恢复' : '暂停' }}
    </button>
    <span class="pause-hint" aria-hidden="true">{{ hoverHint }}</span>
  </span>
</template>

<style scoped>
/*
 * 安静的一枚药丸：发丝描边 + 顺色浅底，坐在暖白纸面上既不刺眼也不会消失。
 * 改之前它用的是 el-fill-color-light（偏冷灰）与 el-border-color-lighter，
 * 在暖白底色上像一块"贴错位置"的系统控件；现在底色与边框都取自 --da-*，
 * 深色主题下会被 token 自动翻转，不需要第二套规则。
 */
.live-badge {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: var(--da-space-2);
  height: 24px;
  padding: 0 var(--da-space-1) 0 9px;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-pill);
  /* 白面而不是 --da-surface-2：它常驻在工具条（surface-2）里，同色底会让药丸只剩一圈描边 */
  background: var(--da-surface);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 22px;
  white-space: nowrap;
  transition: border-color var(--da-dur-fast) var(--da-ease);
}

.live-badge:hover {
  border-color: var(--da-border-strong);
}

.dot {
  flex: none;
}

/* 暂停/后台/未启用：点退成灰，读作"没在跑"而不是"出错了" */
.dot.is-idle {
  background: var(--da-text-faint);
}

/* 降级：琥珀换成警告色，与降级文案同色，一眼看出不是"正常刷新中" */
.dot.da-dot--warn {
  background: var(--da-warning);
}

.label {
  font-weight: var(--da-weight-semibold);
  color: var(--da-text);
}

.is-degraded .label {
  color: var(--da-warning);
}

.is-paused .label,
.is-suspended .label {
  font-weight: var(--da-weight-medium);
  color: var(--da-text-muted);
}

.time {
  font-variant-numeric: tabular-nums;
  color: var(--da-text-muted);
}

/* 暂停/恢复：安静的文字按键，hover 才给一层浅底 */
.toggle {
  height: 20px;
  padding: 0 var(--da-space-2);
  border: none;
  border-radius: var(--da-radius-pill);
  background: transparent;
  color: var(--da-accent-ink);
  font-family: inherit;
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-medium);
  line-height: 20px;
  cursor: pointer;
  transition: background-color var(--da-dur-fast) var(--da-ease),
    color var(--da-dur-fast) var(--da-ease);
}

.toggle:hover {
  background: var(--da-accent-soft);
  color: var(--da-accent-ink);
}

.toggle:focus-visible {
  outline: 2px solid var(--da-accent-ink);
  outline-offset: 1px;
}

/*
 * 悬停提示条：绝对定位在药丸上方，只用 opacity/位移变化，不参与布局——
 * 否则鼠标移上去时工具条会整体跳一下（这是"提示"最常见的实现事故）。
 */
.pause-hint {
  position: absolute;
  bottom: calc(100% + 6px);
  left: 50%;
  z-index: 20;
  padding: 2px var(--da-space-2);
  border: 1px solid var(--da-cta-bg);
  border-radius: var(--da-radius-sm);
  background: var(--da-cta-bg);
  color: var(--da-cta-fg);
  font-size: var(--da-font-2xs);
  line-height: 18px;
  white-space: nowrap;
  pointer-events: none;
  opacity: 0;
  transform: translate(-50%, 2px);
  transition: opacity var(--da-dur-fast) var(--da-ease),
    transform var(--da-dur-fast) var(--da-ease);
}

.live-badge:hover .pause-hint,
.live-badge:focus-within .pause-hint {
  opacity: 1;
  transform: translate(-50%, 0);
}
</style>
