import { enableAutoUnmount } from '@vue/test-utils'
import { afterEach, vi } from 'vitest'

// 每个用例结束后自动卸载组件，并在**卸载前后各等过** Element Plus 表格的防抖窗口
// （`debounce(doLayout, 50)`，见 element-plus/packages/components/table/src/table.mjs）。
//
// 为什么必须这么绕：Element Plus 表格的 `doLayout` 会调用 requestAnimationFrame，
// 而 jsdom 没有实现 rAF。防抖回调一旦排到「用例结束之后」才触发，
// 就会抛 `ReferenceError: requestAnimationFrame is not defined`，
// vitest 记为 Unhandled Error 并以非零码退出 —— 门禁变成偶发假红（实测约 40%）。
//
// 光给 rAF 打桩不够：每个测试文件有独立上下文，文件结束即整体销毁，
// 排到销毁之后的回调必然找不到任何全局函数。唯一可靠的办法是
// **让这些回调在上下文还活着的时候跑完**：
//   1. 卸载前等一次 —— 消化渲染过程中排下的防抖；
//   2. 卸载（`onBeforeUnmount` 里的 `debouncedUpdateLayout.cancel()` 会清掉挂在表上的定时器）；
//   3. 卸载后再等一次 —— 消化卸载期间由残留监听排下的定时器。
//
// Vitest 的 afterEach 后进先出，因此注册顺序 = 「后等待 → 卸载 → 先等待」。
afterEach(async () => {
  await new Promise((resolve) => setTimeout(resolve, 60))
})
enableAutoUnmount(afterEach)
afterEach(async () => {
  await new Promise((resolve) => setTimeout(resolve, 60))
})

// Element Plus 在 jsdom 中会访问 ResizeObserver / matchMedia，非浏览器环境下需要最小桩。
if (typeof globalThis.ResizeObserver === 'undefined') {
  class ResizeObserverStub {
    observe(): void {}
    unobserve(): void {}
    disconnect(): void {}
  }
  vi.stubGlobal('ResizeObserver', ResizeObserverStub)
}

if (typeof window !== 'undefined' && typeof window.matchMedia === 'undefined') {
  vi.stubGlobal(
    'matchMedia',
    (query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: () => {},
      removeListener: () => {},
      addEventListener: () => {},
      removeEventListener: () => {},
      dispatchEvent: () => false,
    }),
  )
}

// requestAnimationFrame / cancelAnimationFrame 兜底。
//
// jsdom 默认不实现 rAF，而 Element Plus 的表格布局（`doLayout`，防抖后调用 rAF）
// 可能把回调排到用例结束之后 —— 一旦 rAF 缺失就抛
// `ReferenceError: requestAnimationFrame is not defined`，vitest 记为
// "Unhandled Errors" 并以非零码退出，门禁偶发假红（实测约 40% 的运行会命中）。
//
// 注意这里用 `configurable: false`：
// 环境销毁时 Vitest 会清理它添加过的全局属性，若 rAF 是可配置的就会被删掉，
// 排到销毁之后的回调仍然会炸。不可配置即让它活到 worker 结束，彻底消除这一类假红。
// 下面 afterEach 的等待仍然保留：让绝大多数回调在环境健康时跑完，少留悬念。
if (typeof globalThis.requestAnimationFrame === 'undefined') {
  Object.defineProperty(globalThis, 'requestAnimationFrame', {
    value: (callback: FrameRequestCallback) => setTimeout(() => callback(Date.now()), 0),
    configurable: false,
    writable: true,
  })
  Object.defineProperty(globalThis, 'cancelAnimationFrame', {
    value: (handle: number) => clearTimeout(handle),
    configurable: false,
    writable: true,
  })
}
