import { computed, onBeforeUnmount, ref, toValue, watch, type ComputedRef, type MaybeRefOrGetter, type Ref } from 'vue'

/**
 * 界面「自适应轮询」——全平台唯一的自动刷新实现（V0.4）。
 *
 * <p>为什么要有这个 composable，而不是每个页面各写一个 `setInterval`：
 * 自动刷新最容易出的四个事故都发生在边角上，逐个页面重复实现必然漂移。
 *
 * 1. **不看的时候别刷**：标签页隐藏即暂停，回到前台补一次。否则一个开了三天的
 *    后台标签页会把请求按"三天 × 每 10 秒"地打出去；
 * 2. **失败不能越刷越猛**：失败后指数退避（默认 2×/4×，封顶 3× 正常间隔）。
 *    网络一断，固定 3 秒的轮询会变成稳定的错误流，还会把后端日志刷满；
 * 3. **不能叠请求**：上一轮没回来就跳过本轮（单飞）。后端慢查询 + 固定间隔
 *    是请求堆积的经典组合；
 * 4. **会话失效必须停**：401 只交给全局拦截器跳登录，这里立刻停摆，
 *    否则登录页背后会持续产出一串 401。
 *
 * <p>它**不负责**任何业务判断（该不该刷新由 `enabled` 决定），也不弹任何提示
 * （静默刷新失败不该在用户面前刷红条，降级状态显示在 {@link LiveBadge} 上）。
 */

/** 刷新的来源：手动点按钮 vs 定时器。业务层据此决定"要不要显示 loading"。 */
export type RefreshSource = 'auto' | 'manual'

export interface AutoRefreshOptions {
  /** 正常节奏（毫秒）。会被夹到 [1000, 600000]。 */
  intervalMs: MaybeRefOrGetter<number>
  /** 是否应该轮询。通常传「存在非终态对象」或「页面可见」。 */
  enabled: MaybeRefOrGetter<boolean>
  /**
   * 执行一次刷新。抛错会被本 composable 捕获并进入退避——
   * 业务层**不要**在自动刷新路径里自己吞异常，否则这里统计不到失败。
   */
  run: (source: RefreshSource) => Promise<void> | void
  /** 定时抖动比例（默认 0.15）：多个标签页同时打开时不要同相位打后端。 */
  jitterRatio?: number
  /** 退避封顶倍数（默认 3）：最慢为正常间隔的 3 倍。 */
  maxBackoffFactor?: number
  /** 用户「暂停自动刷新」的持久化 key；不传则只在本次页面生命周期内有效。 */
  storageKey?: string
}

export interface AutoRefreshHandle {
  /** 最近一次成功刷新的时刻（手动/自动都算）。 */
  lastRunAt: Ref<Date | null>
  /** 最近一次刷新失败的原因（成功后清空）。 */
  lastError: Ref<string>
  /** 是否正在刷新（任意来源）。 */
  refreshing: Ref<boolean>
  /** 是否正在**手动**刷新：只给它绑按钮 loading，避免自动刷新时按钮一直转。 */
  manualRefreshing: Ref<boolean>
  /** 连续失败次数。 */
  failures: Ref<number>
  /** 连续失败 ≥2 次：界面显示"实时已降级"。 */
  degraded: ComputedRef<boolean>
  /** 用户是否手动暂停了自动刷新。 */
  paused: Ref<boolean>
  /** 是否因标签页隐藏而暂停。 */
  suspended: Ref<boolean>
  /** 当前生效的正常间隔（不含抖动）。 */
  intervalMs: ComputedRef<number>
  /** 立即刷新一次（手动按钮用）。 */
  refreshNow: () => Promise<void>
  /** 切换「暂停/恢复」，会写入 storageKey。 */
  togglePause: () => void
}

const MIN_INTERVAL_MS = 1000
const MAX_INTERVAL_MS = 600_000

function readPaused(key?: string): boolean {
  if (!key) return false
  try {
    return localStorage.getItem(key) === '1'
  } catch {
    // 隐私模式/被禁用时 localStorage 会抛：按"未暂停"处理，不影响功能
    return false
  }
}

function writePaused(key: string | undefined, paused: boolean): void {
  if (!key) return
  try {
    localStorage.setItem(key, paused ? '1' : '0')
  } catch {
    // 同上：持久化失败不该让刷新逻辑崩掉
  }
}

/** 401 不外抛：会话已失效，继续轮询只会制造一串登录跳转。 */
function isUnauthorized(error: unknown): boolean {
  const status = (error as { response?: { status?: number } } | null)?.response?.status
  return status === 401
}

export function useAutoRefresh(options: AutoRefreshOptions): AutoRefreshHandle {
  const jitterRatio = options.jitterRatio ?? 0.15
  const maxBackoffFactor = Math.max(1, options.maxBackoffFactor ?? 3)

  const lastRunAt = ref<Date | null>(null)
  const lastError = ref('')
  const refreshing = ref(false)
  const manualRefreshing = ref(false)
  const failures = ref(0)
  const paused = ref(readPaused(options.storageKey))
  const suspended = ref(typeof document !== 'undefined' && document.visibilityState === 'hidden')

  let timer: ReturnType<typeof setTimeout> | null = null
  let inFlight = false
  let disposed = false
  /** 首次激活只排期、不立刻执行：挂载时业务层自己会做一次初始加载。 */
  let everActive = false

  const intervalMs = computed(() => {
    const raw = Number(toValue(options.intervalMs))
    if (!Number.isFinite(raw) || raw <= 0) return MIN_INTERVAL_MS
    return Math.min(MAX_INTERVAL_MS, Math.max(MIN_INTERVAL_MS, Math.round(raw)))
  })

  const active = computed(
    () => !disposed
      && Boolean(toValue(options.enabled))
      && !paused.value
      && !suspended.value,
  )

  const degraded = computed(() => failures.value >= 2)

  function clearTimer(): void {
    if (timer !== null) {
      clearTimeout(timer)
      timer = null
    }
  }

  /** 下一次触发时间：失败退避 + 抖动。 */
  function nextDelay(): number {
    const base = intervalMs.value
    const backoff = failures.value > 0
      ? Math.min(2 ** failures.value, maxBackoffFactor)
      : 1
    const jittered = base * backoff * (1 + (Math.random() * 2 - 1) * jitterRatio)
    return Math.max(MIN_INTERVAL_MS, Math.round(jittered))
  }

  function schedule(): void {
    clearTimer()
    if (!active.value) return
    timer = setTimeout(() => {
      timer = null
      void execute('auto')
    }, nextDelay())
  }

  async function execute(source: RefreshSource): Promise<void> {
    if (disposed) return
    clearTimer()
    // 单飞：上一轮还在飞就只重新排期，不发新请求
    if (inFlight) {
      schedule()
      return
    }
    inFlight = true
    refreshing.value = true
    if (source === 'manual') {
      manualRefreshing.value = true
      // 手动刷新是"我要看最新的"，清掉退避，别让用户陪着等
      failures.value = 0
    }
    try {
      await options.run(source)
      failures.value = 0
      lastError.value = ''
      lastRunAt.value = new Date()
    } catch (error) {
      failures.value += 1
      lastError.value = error instanceof Error ? error.message : String(error)
      if (isUnauthorized(error)) {
        // 会话失效：停摆，等全局拦截器把用户带回登录页
        paused.value = true
        writePaused(options.storageKey, true)
      }
    } finally {
      inFlight = false
      refreshing.value = false
      manualRefreshing.value = false
      schedule()
    }
  }

  async function refreshNow(): Promise<void> {
    await execute('manual')
  }

  function togglePause(): void {
    paused.value = !paused.value
    writePaused(options.storageKey, paused.value)
    if (!paused.value && active.value) {
      void execute('manual')
    }
  }

  // 激活状态变化：变活跃 → 首次只排期，之后每次（如从后台切回）立即补一次；
  // 变不活跃 → 停表，避免"隐藏/暂停后还在跑"。
  watch(active, (on) => {
    if (on) {
      if (everActive) {
        void execute('auto')
      } else {
        everActive = true
        schedule()
      }
    } else {
      clearTimer()
    }
  }, { immediate: true })

  // 间隔本身变了（比如有活跃运行 → 无活跃运行，10s → 60s）：按新节奏重排，
  // 但不立即发请求（刚刷过，没必要补）。
  watch(intervalMs, () => {
    if (active.value) schedule()
  })

  function onVisibilityChange(): void {
    const hidden = document.visibilityState === 'hidden'
    if (suspended.value === hidden) return
    suspended.value = hidden
    // 由下面的 watch(active) 统一处理：隐藏→停表，恢复→立即补一次
  }

  if (typeof document !== 'undefined') {
    document.addEventListener('visibilitychange', onVisibilityChange)
  }

  onBeforeUnmount(() => {
    disposed = true
    clearTimer()
    if (typeof document !== 'undefined') {
      document.removeEventListener('visibilitychange', onVisibilityChange)
    }
  })

  return {
    lastRunAt,
    lastError,
    refreshing,
    manualRefreshing,
    failures,
    degraded,
    paused,
    suspended,
    intervalMs,
    refreshNow,
    togglePause,
  }
}

/** 把小间隔格式化成徽标文案（10s / 1m / 1h），界面不出现裸毫秒数。 */
export function formatInterval(ms: number): string {
  if (ms < 60_000) return `${Math.round(ms / 1000)}s`
  if (ms < 3_600_000) return `${Math.round(ms / 60_000)}m`
  return `${Math.round(ms / 3_600_000)}h`
}
