import { describe, expect, it, vi } from 'vitest'
import type { Router } from 'vue-router'

/**
 * V0.3.0 信息架构路由回归。
 *
 * 两件在验收里最容易回归的事：
 * 1. 一级入口就五个（多了挤爆顶栏，少了让人找不到功能）；
 * 2. 旧地址仍然可达（书签与外部文档里的 `/settings`、`/audit`、`/migrations` 不能 404）。
 *
 * 注意：登录态在模块初始化时从 sessionStorage 读入，所以这里必须
 * `resetModules()` + 动态 import，才能真正模拟"已登录 / 未登录"两种起点。
 */
async function buildRouter(loggedIn: boolean, role = 'ADMIN'): Promise<Router> {
  vi.resetModules()
  sessionStorage.clear()
  localStorage.clear()
  if (loggedIn) {
    sessionStorage.setItem('dataark.token', 'test-token')
    sessionStorage.setItem(
      'dataark.user',
      JSON.stringify({ id: 'u1', username: 'admin', role, displayName: '管理员' }),
    )
  }
  // 必须用真实 router 实例：登录守卫与 adminOnly 守卫都注册在它上面。
  // 用 routes 另建一个 router 测不到守卫，会让"未登录跳转"用例假通过。
  const mod = await import('@/router')
  return mod.default as Router
}

describe('V0.3.0 路由与导航', () => {
  it('`/` 落到运行总览，默认首页不再是环境自检', { timeout: 60000 }, async () => {
    const router = await buildRouter(true)
    await router.push('/')
    expect(router.currentRoute.value.name).toBe('overview')
    expect(router.currentRoute.value.path).toBe('/overview')
  })

  it('五个一级入口都能解析到真实页面', { timeout: 60000 }, async () => {
    const router = await buildRouter(true)
    const entries: [string, string][] = [
      ['/overview', 'overview'],
      ['/tasks', 'tasks'],
      ['/datasources', 'datasources'],
      ['/migration', 'migration'],
      ['/ops/environment', 'ops-environment'],
    ]
    for (const [path, name] of entries) {
      await router.push(path)
      expect(router.currentRoute.value.name, `${path} 应解析到 ${name}`).toBe(name)
    }
  })

  it('旧路由兼容：/settings、/audit、/migrations、/ops 都能落到新页面', { timeout: 60000 }, async () => {
    const router = await buildRouter(true)
    const legacy: [string, string][] = [
      ['/settings', 'ops-environment'],
      ['/audit', 'ops-audit'],
      ['/migrations', 'migration'],
      ['/ops', 'ops-environment'],
    ]
    for (const [path, expected] of legacy) {
      await router.push(path)
      expect(router.currentRoute.value.name, `旧地址 ${path} 应重定向到 ${expected}`).toBe(expected)
    }
  })

  it('未知路径回落到总览，而不是白屏', { timeout: 60000 }, async () => {
    const router = await buildRouter(true)
    await router.push('/no-such-page')
    expect(router.currentRoute.value.name).toBe('overview')
  })

  it('任务详情路由带 id', { timeout: 60000 }, async () => {
    const router = await buildRouter(true)
    await router.push('/tasks/task_demo')
    expect(router.currentRoute.value.name).toBe('task-detail')
    expect(router.currentRoute.value.params.id).toBe('task_demo')
  })

  it('未登录访问业务页跳登录并保留 redirect', async () => {
    const router = await buildRouter(false)
    await router.push('/overview')
    expect(router.currentRoute.value.name).toBe('login')
    expect(router.currentRoute.value.query.redirect).toBe('/overview')
  })

  it('登录页是 public，不会被守卫拦住', async () => {
    const router = await buildRouter(false)
    await router.push('/login')
    expect(router.currentRoute.value.name).toBe('login')
  })

  it('审计页对非管理员不可进入（回到总览，而不是点进去吃 403）', { timeout: 60000 }, async () => {
    const router = await buildRouter(true, 'OPERATOR')
    await router.push('/ops/audit')
    expect(router.currentRoute.value.name).toBe('overview')
  })
})
