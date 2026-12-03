//
// B09：真实浏览器里的任务运行页 E2E（ego-browser 执行）
//
// 参数由 run.sh 以占位符注入（ego-browser 脚本不继承 shell 环境变量）：
//   __TASK_ID__ / __WEB_URL__ / __ARTIFACT_DIR__
//
// 断言的是**验收口径**：启动 → 状态变 RUNNING → 停止 → 状态变 STOPPED。
// 另外顺手确认 B64 新增的切换区块在真实页面里渲染出来了（防止只在 jsdom 里"能渲染"）。
//
// 为什么每一步都截图：浏览器 E2E 的价值一半在"跑通"，一半在"出问题能看见现场"。
// 截图写到 .work/artifacts/（已被 .gitignore 忽略），失败时可直接看。
//

const TASK_ID = "__TASK_ID__"
const WEB_URL = "__WEB_URL__"
const ARTIFACT_DIR = "__ARTIFACT_DIR__"
const ADMIN_PASSWORD = "__ADMIN_PASSWORD__"

// 收敛预算（毫秒）：**必须与后端巡检间隔匹配**，否则会得出错误结论。
//   - 本机 stub：DATAARK_ENGINE_STATUS_INTERVAL_SECONDS=2，3 秒轮询 → 8 秒足够；
//   - 真实部署：巡检默认 30 秒，此时"30 秒内自动收敛"才是正确预期。
// 断言的是"不点刷新也能自己收敛"这件事；耗时只是把后端地板如实算进去。
const RAW_BUDGET = "__CONVERGE_BUDGET_MS__"
const CONVERGE_BUDGET_MS = /^\d+$/.test(RAW_BUDGET) ? Number(RAW_BUDGET) : 8000

const { mkdir } = await import("node:fs/promises")
await mkdir(ARTIFACT_DIR, { recursive: true })

const checked = []
function assert(condition, message) {
  if (!condition) {
    throw new Error("断言失败：" + message)
  }
  checked.push(message)
  // 逐条打印：失败时也能看到"已经验到哪一步"，而不是只看到一个 throw
  console.log("[assert ok] " + message)
}

const spaceName = "dataark-b09-run-page"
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

// ---------------------------------------------------------------- 登录
// 前端路由守卫要求登录（后端也启用鉴权），所以走真实的登录表单，而不是给页面塞 token。
//
// 关键：浏览器 space 会被跨轮复用，localStorage 里可能还留着**上一次后端**的 token。
// 那个 token 在新库上无效：守卫先放行、接口再 401、随后被踢回登录页——
// 脚本如果只在"当前 URL 含 /login"时才登录，就会错过这一跳（上一轮就是这么失败的）。
// 所以这里先无条件清掉本地会话，再从 /login 走确定的登录流程。
await page.goto(WEB_URL + "/login")
await page.evaluate(() => {
  try { localStorage.clear(); sessionStorage.clear() } catch { /* 忽略 */ }
})
await page.goto(WEB_URL + "/login")
await page.waitForSelector('loc=css:[data-test="login-page"]', { state: "visible", timeout: 30000 })

// el-input 会把 data-test 透传到内部 input，逗号选择器两种形态都能命中
await page.fill('loc=css:input[data-test="login-username"], [data-test="login-username"] input', "admin")
await page.fill('loc=css:input[data-test="login-password"], [data-test="login-password"] input', ADMIN_PASSWORD)
await shot("00-login")
await page.click('loc=css:[data-test="login-submit"]', { label: "提交登录" })
await page.waitForFunction(() => !location.pathname.startsWith("/login"), undefined, { timeout: 30000 })
assert(true, "用管理员账号真实登录成功")

// ---------------------------------------------------------------- 任务页
await page.goto(WEB_URL + "/tasks")
await page.waitForSelector('loc=css:[data-test="task-table"]', { state: "visible", timeout: 30000 })
await page.waitForTimeout(1500)

// 明确区分"任务在跑"与"没渲染出来"：在别人的环境上，误停一个正在同步的任务是不可接受的
const rowState = await page.evaluate((id) => ({
  start: !!document.querySelector(`[data-test="task-start-${id}"]`),
  stop: !!document.querySelector(`[data-test="task-stop-${id}"]`),
}), TASK_ID)
// 明确区分"任务在跑"与"没渲染出来"：
// - 已在运行：**跳过启动**，直接验证 R1 真正关心的那一段「停止 → 不点刷新自动收敛」；
//   真实环境里重新起一个 CDC 作业要重做全量快照，没有理由为了脚本整齐再起一次。
// - 未运行：正常走启动。
const startingFresh = rowState.start
if (!startingFresh && !rowState.stop) {
  throw new Error(`任务 ${TASK_ID} 既没有「启动」也没有「停止」按钮，页面状态异常`)
}
if (!startingFresh) {
  console.log("[flow] 任务已在运行：跳过启动，直接验证「停止 → 自动收敛」")
}

if (startingFresh) {
  await page.waitForSelector(`loc=css:[data-test="task-start-${TASK_ID}"]`, { state: "visible", timeout: 30000 })
  assert(true, "任务列表渲染出目标任务的「启动」按钮")
  await shot("01-task-list")

  // ---------------------------------------------------------------- 启动
  await page.click(`loc=css:[data-test="task-start-${TASK_ID}"]`, { label: "点击启动任务" })

  // 真实 Flink CDC 提交要编译 pipeline 再提交，实测约 36 秒；列表又是 15 秒一轮，
  // 所以这里必须给足窗口（stub 环境 2 秒巡检，几十秒内就会亮）。
  await page.waitForFunction(() => {
    const el = document.querySelector('[data-test^="task-run-status-"]')
    return !!el && el.textContent.includes("运行中")
  }, undefined, { timeout: Math.max(120000, CONVERGE_BUDGET_MS * 2) })
  assert(true, "列表状态列出现「运行中」")
  await shot("02-list-running")
} else {
  await shot("01-task-list-already-running")
}

// ---------------------------------------------------------------- 打开运行弹窗
// V0.3.0 起行内动作收敛进「更多」菜单（ADR-0048）：运行记录不在行首按钮上，
// 必须先展开菜单再点菜单项。直接点 task-runs-<id> 会拿到 0 个元素（本脚本曾因此失效）。
await page.click(`loc=css:[data-test="task-more-${TASK_ID}"]`, { label: "展开行内更多菜单" })
await page.waitForSelector(`loc=css:[data-test="task-runs-${TASK_ID}"]`, { state: "visible", timeout: 10000 })
await page.click(`loc=css:[data-test="task-runs-${TASK_ID}"]`, { label: "打开运行记录" })
await page.waitForSelector('loc=css:[data-test="run-table"]', { state: "visible", timeout: 20000 })

// 弹窗内的活跃运行横幅应出现，且状态是运行中。
// 必须用「有界等待」而不是读一次就断言：表格容器先渲染、runs 数据后到，
// 真实网络下这个间隙有几百毫秒（本机 stub 太快，曾掩盖这个竞态）。
await page.waitForFunction(() => {
  const el = document.querySelector('[data-test="run-active"]')
  return !!el && el.textContent.includes("运行中")
}, undefined, { timeout: 30000 })
assert(true, "运行弹窗的活跃运行横幅显示「运行中」")

// B64：切换区块必须真实渲染（只在 jsdom 里测过不算数）
const hasSwitchover = await page.evaluate(
  () => !!document.querySelector('[data-test="switchover-panel"]'),
)
assert(hasSwitchover, "B64 的「配置升级切换」区块在真实页面中渲染")
await shot("03-runs-dialog-running")

// ---------------------------------------------------------------- R1 前置：轮询真的在跑
//
// 为什么单独证这一步：平台的「停止」是**同步到终态**的（等 savepoint 完成才返回），
// 点完按钮后 onStop 自己会 load() 一次，界面因此变「已停止」——
// 那样根本证明不了自动刷新在工作。所以必须在**运行中、不点任何按钮**时观察有没有自发的请求。
// 观察窗口取 4 秒：必须**大于**弹窗轮询间隔（3 秒）才能至少观测到一轮自发的刷新，
// 又不能太长——本地 stub 环境的 run 大约 8 秒后就会被收敛成 FAILED（真实 Flink 不会），
// 窗口拉长到 8 秒时本机基线会因此失败。真机上 4 秒同样能证明"轮询在跑"（见 ADR-0053 复验记录）。
const pollBefore = await apiRequestCount()
await page.waitForTimeout(4000)
const pollAfter = await apiRequestCount()
const pollDelta = pollAfter - pollBefore
assert(pollDelta > 0, `运行中不点任何按钮，弹窗 4 秒内自行发出 ${pollDelta} 个请求（3 秒一轮）`)

const autoHintVisible = await page.evaluate(
  () => !!document.querySelector('[data-test="runs-auto-hint"]'),
)
assert(autoHintVisible, "运行弹窗显示「自动刷新中」标记")
await shot("03b-auto-polling")

// ---------------------------------------------------------------- 停止
// 诊断：失败时最怕"只知道等不到按钮"。先把弹窗里有啥打出来（页签、行数、关键 data-test）。
const dialogDiag = await page.evaluate(() => {
  const dialog = document.querySelector('[data-test="run-dialog"]')
  if (!dialog) return { dialog: false }
  const table = dialog.querySelector('[data-test="run-table"]')
  return {
    dialog: true,
    rows: table ? table.querySelectorAll("tbody tr").length : -1,
    activeTab: dialog.querySelector(".el-tabs__item.is-active")?.textContent?.trim() ?? "",
    tabs: Array.from(dialog.querySelectorAll(".el-tabs__item")).map((el) => el.textContent.trim()),
    rowStatuses: Array.from(dialog.querySelectorAll('[data-test^="run-status-"]'))
      .map((el) => el.textContent.trim()).slice(0, 5),
    rowTests: Array.from(table ? table.querySelectorAll("[data-test]") : [])
      .map((el) => el.getAttribute("data-test")).slice(0, 8),
  }
})
console.log("[diag] " + JSON.stringify(dialogDiag))

// 有界等待而不是"读一次"：表格在自动刷新期间会重渲染，那一瞬间按钮可能不在 DOM 里。
// 单次读取在快环境里偶尔也能过，属于典型的偶发假红（本机就复现了一次）。
await page.waitForSelector('loc=css:[data-test^="run-stop-"]', { state: "visible", timeout: 20000 })
const stopSelector = await page.evaluate(() => {
  const el = document.querySelector('[data-test^="run-stop-"]')
  return el ? el.getAttribute("data-test") : ""
})
assert(!!stopSelector, "运行列表里出现「停止」按钮（活跃 run 才有）")

// V0.4 / R1：点完「停止」之后**不再点任何刷新**，只等界面自己收敛。
// 这里记录耗时：后端巡检 2 秒一轮 + 弹窗 3 秒一轮，正常应在 8 秒内看到「已停止」。
const stopClickedAt = Date.now()
await page.click(`loc=css:[data-test="${stopSelector}"]`, { label: "点击停止运行" })

// 状态收敛：RUNNING → STOPPING → STOPPED（本机 stub 巡检 2 秒一轮；真实部署默认 30 秒）
const waitTimeout = Math.max(20000, CONVERGE_BUDGET_MS + 15000)
await page.waitForFunction(() => {
  const tags = Array.from(document.querySelectorAll('[data-test^="run-status-"]'))
  return tags.some((el) => el.textContent.includes("已停止"))
}, undefined, { timeout: waitTimeout })
const convergeMs = Date.now() - stopClickedAt
assert(
  convergeMs <= CONVERGE_BUDGET_MS,
  `停止后 ${convergeMs}ms 自动收敛为「已停止」（未点击任何刷新按钮；预算 ${CONVERGE_BUDGET_MS}ms）`,
)
await shot("04-runs-dialog-stopped")

// 列表状态也应回到「未运行」
// 关闭弹窗后父页会立刻补一次自动刷新（enabled: false → true），所以这里同样不点刷新。
await page.click('loc=css:[data-test="run-dialog-close"]', { label: "关闭运行记录弹窗" })
await page.waitForFunction(() => {
  const el = document.querySelector('[data-test^="task-run-status-"]')
  return !el || !el.textContent.includes("运行中")
}, undefined, { timeout: Math.max(45000, CONVERGE_BUDGET_MS + 15000) })
assert(true, "关闭弹窗后列表状态自动回到「未运行」（未点刷新）")
await shot("05-list-stopped")

// ---------------------------------------------------------------- R6：不该轮询的页面必须零轮询
//
// 依据 ADR-0053 §4.3：审计日志是证据链（自动刷新会让表格在阅读时跳动、选中项丢失）、
// 数据浏览/SQL 控制台会重复打业务库（触碰安全红线）、迁移报告是一次性解析结果。
// 这三页一旦被"顺手加上轮询"，代价不是性能，而是**误导与越权读**。
//
// 测法：导航到目标页 → 等初始加载落地 → 记下当前文档的 /api 请求数 → 静置 35 秒
// （大于我们任何一处轮询间隔 15s/30s）→ 再数一次，增量必须为 0。
// 用 performance 资源条目而不是 CDP 监听：导航后时间线随文档重置，天然按页隔离。
//
// 注意：这里**不能**用模块级 const 存路径前缀。apiRequestCount 是函数声明（会被提升），
// 而 R1 段在文件更早的位置就调用它；若前缀是 const，会出现 TDZ
// （实测报 "Cannot access 'API_MARK' before initialization"）。所以字面量内联进函数。
async function apiRequestCount() {
  return page.evaluate((mark) => performance.getEntriesByType("resource")
    .filter((entry) => entry.name.includes(mark)).length, "/api/")
}

async function assertNoPolling(label, url, waitMs = 35000) {
  await page.goto(url)
  await page.waitForLoadState("networkidle").catch(() => {})
  // 初始加载（列表/结构）不算轮询，先让它落地再取基线
  await page.waitForTimeout(2000)
  const before = await apiRequestCount()
  await page.waitForTimeout(waitMs)
  const after = await apiRequestCount()
  const delta = after - before
  assert(delta === 0, `${label}：静置 ${Math.round(waitMs / 1000)} 秒零轮询（实际新增 ${delta} 个请求）`)
  return delta
}

await assertNoPolling("审计日志", WEB_URL + "/ops/audit")
await shot("06-audit")

await assertNoPolling("Kettle 迁移", WEB_URL + "/migration")
await shot("07-migration")

// 数据浏览 / SQL 控制台：需要一个真实数据源 id（seed.py 已通过 API 造好）
const datasourceId = await page.evaluate(async () => {
  const token = sessionStorage.getItem("dataark.token")
  const response = await fetch("/api/v1/datasources", {
    headers: { Authorization: "Bearer " + token },
  })
  const body = await response.json()
  const first = Array.isArray(body?.data) ? body.data[0] : null
  return first?.id ?? ""
})
assert(!!datasourceId, "存在数据源，可进入数据浏览 / SQL 控制台")
await assertNoPolling("数据浏览 / SQL 控制台", WEB_URL + "/datasources/" + datasourceId + "/browse")
await shot("08-browse")

console.log(JSON.stringify({
  taskId: TASK_ID,
  url: await page.url(),
  title: await page.title(),
  assertions: checked,
  screenshots: ARTIFACT_DIR,
}, null, 2))
