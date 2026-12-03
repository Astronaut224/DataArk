//
// 远程实例「任务清单」只读发现（ego-browser 执行）
//
// 用途：在别人的服务器上验 R1 之前，先把「可操作哪个任务」摆到台面上让人确认。
// 这个脚本**只读**：登录 + 拉任务列表 + 截图，不启动、不停止、不改任何配置。
//
// 参数由 remote-verify.sh 注入：
//   __WEB_URL__ / __ADMIN_PASSWORD__ / __ARTIFACT_DIR__
//

const WEB_URL = "__WEB_URL__"
const ARTIFACT_DIR = "__ARTIFACT_DIR__"

const { mkdir } = await import("node:fs/promises")
await mkdir(ARTIFACT_DIR, { recursive: true })

const spaceName = "dataark-remote-verify"
let task
try {
  task = await taskSpace(spaceName)
} catch {
  task = await taskSpace(spaceName)
}
const page = task.page("p1")

const shot = async (name) => {
  const path = `${ARTIFACT_DIR}/${name}.png`
  await page.screenshot({ path })
  return path
}

// 复用 space 时本地可能残留上一轮的 token：无条件清掉再从 /login 走真实登录
await page.goto(WEB_URL + "/login")
await page.evaluate(() => {
  try { localStorage.clear(); sessionStorage.clear() } catch { /* 忽略 */ }
})
await page.goto(WEB_URL + "/login")
await page.waitForSelector('loc=css:[data-test="login-page"]', { state: "visible", timeout: 30000 })
await page.fill('loc=css:input[data-test="login-username"], [data-test="login-username"] input', "admin")
await page.fill('loc=css:input[data-test="login-password"], [data-test="login-password"] input', "__ADMIN_PASSWORD__")
await page.click('loc=css:[data-test="login-submit"]', { label: "提交登录" })
await page.waitForFunction(() => !location.pathname.startsWith("/login"), undefined, { timeout: 30000 })

await page.goto(WEB_URL + "/tasks")
await page.waitForSelector('loc=css:[data-test="task-table"]', { state: "visible", timeout: 30000 })
// 等首屏数据落地（表格行渲染完再取 API，避免拿到空列表）
await page.waitForTimeout(1500)

// 用页面内的 token 直接查接口：比解析 DOM 文本可靠，能拿到真实 taskId 与活跃状态
const inventory = await page.evaluate(async () => {
  const token = sessionStorage.getItem("dataark.token")
  const headers = { Authorization: "Bearer " + token }
  const readJson = async (url) => {
    const response = await fetch(url, { headers })
    return response.ok ? response.json() : { data: [] }
  }
  const [tasksBody, activeBody] = await Promise.all([
    readJson("/api/v1/tasks"),
    readJson("/api/v1/runs/active"),
  ])
  const tasks = Array.isArray(tasksBody?.data) ? tasksBody.data : []
  const activeRuns = Array.isArray(activeBody?.data) ? activeBody.data : []
  return tasks.map((item) => {
    const run = activeRuns.find((candidate) => candidate.taskId === item.id)
    return {
      id: item.id,
      name: item.name,
      tables: Array.isArray(item.tables) ? item.tables.length : 0,
      serverId: item.serverId ?? null,
      activeRunStatus: run ? run.status : null,
    }
  })
})

await shot("00-task-inventory")

console.log(JSON.stringify({
  mode: "discover",
  webUrl: WEB_URL,
  url: await page.url(),
  taskCount: inventory.length,
  // 只统计，不猜：running 的任务绝不能拿来验 R1（会打断真实同步）
  running: inventory.filter((item) => item.activeRunStatus !== null).length,
  tasks: inventory,
  screenshots: ARTIFACT_DIR,
}, null, 2))
