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
</script>

<template>
  <span
    class="live-badge"
    :class="{ 'is-paused': paused, 'is-degraded': degraded, 'is-suspended': suspended }"
    data-test="live-badge"
  >
    <span class="dot" :class="{ 'is-spinning': spinning }" aria-hidden="true" />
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
  </span>
</template>

<style scoped>
.live-badge {
  display: inline-flex;
  align-items: center;
  gap: var(--da-space-2, 6px);
  padding: 2px 4px 2px 8px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 999px;
  background: var(--el-fill-color-light);
  color: var(--da-text-muted, var(--el-text-color-secondary));
  font-size: var(--da-font-sm, 12px);
  line-height: 20px;
  white-space: nowrap;
}

.dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--el-color-success);
  flex: none;
}

.is-spinning .dot {
  animation: live-pulse 2s ease-in-out infinite;
}

.is-paused .dot {
  background: var(--el-text-color-placeholder);
}

.is-degraded .dot {
  background: var(--el-color-warning);
}

.label {
  font-weight: 500;
}

.is-degraded .label {
  color: var(--el-color-warning);
}

.time {
  font-variant-numeric: tabular-nums;
  opacity: 0.85;
}

.toggle {
  border: none;
  background: transparent;
  padding: 0 6px;
  border-radius: 999px;
  color: var(--el-color-primary);
  font-size: inherit;
  cursor: pointer;
  line-height: inherit;
}

.toggle:hover {
  background: var(--el-fill-color);
}

.toggle:focus-visible {
  outline: 2px solid var(--el-color-primary);
  outline-offset: 1px;
}

/* 尊重「减少动态效果」偏好：动效只是锦上添花，不该成为无障碍问题 */
@media (prefers-reduced-motion: reduce) {
  .is-spinning .dot {
    animation: none;
  }
}

@keyframes live-pulse {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.35; }
}
</style>
