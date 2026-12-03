import { mount, flushPromises } from '@vue/test-utils'
import { defineComponent, h, ref } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useAutoRefresh, type AutoRefreshOptions, type AutoRefreshHandle } from '@/composables/useAutoRefresh'

/**
 * 自动刷新轮询器（V0.4）。
 *
 * 这些用例守的是四个"线上会变成事故"的边角：不看的时候别刷、失败别越刷越猛、
 * 请求别叠加、会话失效要停。页面级用例只能证明"调过一次接口"，证明不了这四件事。
 *
 * 注意：composable 用了 onBeforeUnmount，必须在组件上下文里运行，所以用 withSetup 挂一个空组件。
 */

function withSetup(options: AutoRefreshOptions): {
  handle: AutoRefreshHandle
  wrapper: ReturnType<typeof mount>
} {
  let handle!: AutoRefreshHandle
  const Comp = defineComponent({
    setup() {
      handle = useAutoRefresh({ jitterRatio: 0, ...options })
      return () => h('div')
    },
  })
  const wrapper = mount(Comp)
  return { handle, wrapper }
}

/** 模拟标签页切换：jsdom 的 visibilityState 是只读的，只能重定义。 */
function setVisibility(state: 'visible' | 'hidden'): void {
  Object.defineProperty(document, 'visibilityState', { value: state, configurable: true })
  document.dispatchEvent(new Event('visibilitychange'))
}

beforeEach(() => {
  vi.useFakeTimers()
  setVisibility('visible')
})

afterEach(() => {
  // 必须先恢复真实定时器：tests/setup.ts 的 afterEach 会用真实 setTimeout 等待表格防抖，
  // 假定时器会让那段等待永远不 resolve，整个 worker 卡死。
  vi.useRealTimers()
})

describe('useAutoRefresh', () => {
  it('首次激活只排期、不立刻执行（初始加载由页面自己负责）', async () => {
    const run = vi.fn().mockResolvedValue(undefined)
    const { wrapper } = withSetup({ intervalMs: 5000, enabled: true, run })

    expect(run).not.toHaveBeenCalled()

    await vi.advanceTimersByTimeAsync(5000)
    expect(run).toHaveBeenCalledTimes(1)
    expect(run).toHaveBeenCalledWith('auto')

    wrapper.unmount()
  })

  it('enabled=false 时完全不发请求（没有活跃作业就别刷）', async () => {
    const run = vi.fn().mockResolvedValue(undefined)
    const { wrapper } = withSetup({ intervalMs: 3000, enabled: false, run })

    await vi.advanceTimersByTimeAsync(30_000)
    expect(run).not.toHaveBeenCalled()

    wrapper.unmount()
  })

  it('单飞：上一轮没回来就跳过本轮，不叠加请求', async () => {
    let resolveFirst!: () => void
    const run = vi.fn()
      .mockImplementationOnce(() => new Promise<void>((resolve) => { resolveFirst = resolve }))
      .mockResolvedValue(undefined)

    const { wrapper } = withSetup({ intervalMs: 1000, enabled: true, run })

    await vi.advanceTimersByTimeAsync(1000)
    expect(run).toHaveBeenCalledTimes(1)

    // 第一轮还挂着，再过 3 个周期也不该发新请求
    await vi.advanceTimersByTimeAsync(3000)
    expect(run).toHaveBeenCalledTimes(1)

    resolveFirst()
    await vi.advanceTimersByTimeAsync(0)
    // 第一轮结束后才继续排期
    await vi.advanceTimersByTimeAsync(1000)
    expect(run).toHaveBeenCalledTimes(2)

    wrapper.unmount()
  })

  it('失败后退避，而不是按原节奏持续打后端', async () => {
    const run = vi.fn().mockRejectedValue(new Error('boom'))
    const { handle, wrapper } = withSetup({ intervalMs: 1000, enabled: true, run })

    await vi.advanceTimersByTimeAsync(1000)
    expect(run).toHaveBeenCalledTimes(1)
    expect(handle.failures.value).toBe(1)

    // 退避 2×：第 1 秒不会重试，第 2 秒才重试
    await vi.advanceTimersByTimeAsync(1000)
    expect(run).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(1000)
    expect(run).toHaveBeenCalledTimes(2)

    // 退避 4×：失败第二次后要等 4 秒
    await vi.advanceTimersByTimeAsync(2000)
    expect(run).toHaveBeenCalledTimes(2)
    await vi.advanceTimersByTimeAsync(2000)
    expect(run).toHaveBeenCalledTimes(3)

    wrapper.unmount()
  })

  it('连续失败 2 次标记为降级，成功后自动恢复', async () => {
    const run = vi.fn()
      .mockRejectedValueOnce(new Error('boom'))
      .mockRejectedValueOnce(new Error('boom'))
      .mockResolvedValue(undefined)

    const { handle, wrapper } = withSetup({ intervalMs: 1000, enabled: true, run })

    await vi.advanceTimersByTimeAsync(1000)
    expect(handle.degraded.value).toBe(false)

    await vi.advanceTimersByTimeAsync(2000)
    expect(handle.degraded.value).toBe(true)

    // 第二次失败后按 3× 封顶，3 秒后这一轮成功：降级必须清掉（不能永久标红）
    await vi.advanceTimersByTimeAsync(3000)
    expect(run).toHaveBeenCalledTimes(3)
    expect(handle.degraded.value).toBe(false)
    expect(handle.failures.value).toBe(0)

    wrapper.unmount()
  })

  it('标签页隐藏时暂停，回到前台立即补一次', async () => {
    const run = vi.fn().mockResolvedValue(undefined)
    const { wrapper } = withSetup({ intervalMs: 1000, enabled: true, run })

    await vi.advanceTimersByTimeAsync(1000)
    expect(run).toHaveBeenCalledTimes(1)

    setVisibility('hidden')
    await vi.advanceTimersByTimeAsync(10_000)
    expect(run).toHaveBeenCalledTimes(1)

    setVisibility('visible')
    await vi.advanceTimersByTimeAsync(0)
    // 恢复瞬间补一次，而不是让用户等到下一个周期
    expect(run).toHaveBeenCalledTimes(2)

    wrapper.unmount()
  })

  it('用户暂停后不再请求，恢复时立即刷新一次', async () => {
    const run = vi.fn().mockResolvedValue(undefined)
    const { handle, wrapper } = withSetup({ intervalMs: 1000, enabled: true, run })

    handle.togglePause()
    await vi.advanceTimersByTimeAsync(5000)
    expect(run).not.toHaveBeenCalled()

    handle.togglePause()
    await vi.advanceTimersByTimeAsync(0)
    expect(run).toHaveBeenCalledTimes(1)
    expect(run).toHaveBeenLastCalledWith('manual')

    wrapper.unmount()
  })

  it('暂停状态按 storageKey 持久化（切页面回来仍记得）', async () => {
    const key = 'dataark.test.auto'
    localStorage.removeItem(key)

    const first = withSetup({ intervalMs: 1000, enabled: true, run: vi.fn(), storageKey: key })
    first.handle.togglePause()
    expect(localStorage.getItem(key)).toBe('1')
    first.wrapper.unmount()

    const second = withSetup({ intervalMs: 1000, enabled: true, run: vi.fn(), storageKey: key })
    expect(second.handle.paused.value).toBe(true)
    second.wrapper.unmount()

    localStorage.removeItem(key)
  })

  it('401 时立即停摆，不制造 401 风暴', async () => {
    const run = vi.fn().mockRejectedValue(Object.assign(new Error('unauthorized'), {
      response: { status: 401 },
    }))
    const { handle, wrapper } = withSetup({ intervalMs: 1000, enabled: true, run })

    await vi.advanceTimersByTimeAsync(1000)
    expect(run).toHaveBeenCalledTimes(1)
    expect(handle.paused.value).toBe(true)

    await vi.advanceTimersByTimeAsync(10_000)
    expect(run).toHaveBeenCalledTimes(1)

    wrapper.unmount()
  })

  it('卸载后不再发请求（路由切走后不能继续轮询）', async () => {
    const run = vi.fn().mockResolvedValue(undefined)
    const { wrapper } = withSetup({ intervalMs: 1000, enabled: true, run })

    wrapper.unmount()
    await vi.advanceTimersByTimeAsync(10_000)
    expect(run).not.toHaveBeenCalled()
  })

  it('间隔变化时按新节奏重排（有活跃运行 10s → 无活跃 60s）', async () => {
    const run = vi.fn().mockResolvedValue(undefined)
    // 必须用 ref：composable 通过 toValue() 读取间隔，非响应式的普通变量不会触发重排
    const interval = ref(1000)
    const { wrapper } = withSetup({
      intervalMs: interval,
      enabled: true,
      run,
    })

    await vi.advanceTimersByTimeAsync(1000)
    expect(run).toHaveBeenCalledTimes(1)

    interval.value = 5000
    await flushPromises()
    await vi.advanceTimersByTimeAsync(1000)
    // 刚刷过就改节奏：不立即再刷一次，只是下一次推迟
    expect(run).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(4000)
    expect(run).toHaveBeenCalledTimes(2)

    wrapper.unmount()
  })

  it('refreshNow 立即刷新并清掉退避，用户不必等失败重试', async () => {
    const run = vi.fn()
      .mockRejectedValueOnce(new Error('boom'))
      .mockResolvedValue(undefined)
    const { handle, wrapper } = withSetup({ intervalMs: 1000, enabled: true, run })

    await vi.advanceTimersByTimeAsync(1000)
    expect(handle.failures.value).toBe(1)

    await handle.refreshNow()
    expect(run).toHaveBeenCalledTimes(2)
    expect(handle.failures.value).toBe(0)
    expect(handle.lastRunAt.value).not.toBeNull()

    wrapper.unmount()
  })

  it('间隔被夹到安全区间（防止误配 1ms 把后端打爆）', async () => {
    const run = vi.fn().mockResolvedValue(undefined)
    const { handle, wrapper } = withSetup({ intervalMs: 1, enabled: true, run })

    expect(handle.intervalMs.value).toBe(1000)
    await vi.advanceTimersByTimeAsync(999)
    expect(run).not.toHaveBeenCalled()
    await vi.advanceTimersByTimeAsync(1)
    expect(run).toHaveBeenCalledTimes(1)

    wrapper.unmount()
  })
})
