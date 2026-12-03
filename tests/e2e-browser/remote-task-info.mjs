//
// 远端「R1 前置体检」：只读，判断"启动这个任务"会不会重跑全量 / 写数据
//
// 为什么需要它：本机 E2E 里的作业是 stub，点启动最多是个假 JobID；但在真实的跨网环境，
// 点「启动」= 真提交 Flink CDC 作业。若 scan.startup.mode 是 initial，会**重新做一次全量快照**，
// 对目标端就是一次重放。动手前必须把这些事实摆出来，而不是想当然。
//
// 只打印判断所需的字段，**不打印整段 YAML**（里面即便脱敏过，也没有必要外带）。
//
// 参数由 remote-verify.sh 注入：__WEB_URL__ / __ADMIN_PASSWORD__ / __ARTIFACT_DIR__ / __TASK_ID__
//

const WEB_URL = "__WEB_URL__"
const TASK_ID = "__TASK_ID__"
const ARTIFACT_DIR = "__ARTIFACT_DIR__"

const { mkdir } = await import("node:fs/promises")
await mkdir(ARTIFACT_DIR, { recursive: true })

let task
try {
  task = await taskSpace("dataark-remote-verify")
} catch {
  task = await taskSpace("dataark-remote-verify")
}
const page = task.page("p1")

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

const info = await page.evaluate(async (id) => {
  const token = sessionStorage.getItem("dataark.token")
  const headers = { Authorization: "Bearer " + token }
  const readJson = async (url) => {
    const response = await fetch(url, { headers })
    return response.ok ? response.json() : { data: null, httpStatus: response.status }
  }
  const [taskBody, versionsBody, activeBody, capacityBody, runsBody] = await Promise.all([
    readJson(`/api/v1/tasks/${encodeURIComponent(id)}`),
    readJson(`/api/v1/tasks/${encodeURIComponent(id)}/versions`),
    readJson("/api/v1/runs/active"),
    readJson("/api/v1/engine/capacity"),
    readJson(`/api/v1/tasks/${encodeURIComponent(id)}/runs`),
  ])

  const detail = taskBody?.data ?? null
  const versions = Array.isArray(versionsBody?.data) ? versionsBody.data : []
  const latest = versions.length
    ? versions.reduce((acc, item) => (item.version > acc.version ? item : acc), versions[0])
    : null

  // 列表接口不返回 yamlPreview（只在单个版本详情里），所以拿到版本号后再取一次。
  // 少了这一步就会误判成"没有启动模式"——真实环境里那种误判代价很高。
  let yaml = latest?.yamlPreview ?? ""
  let versionDetailHttp = null
  let versionDetailKeys = []
  if (!yaml && latest?.version != null) {
    const response = await fetch(
      `/api/v1/tasks/${encodeURIComponent(id)}/versions/${latest.version}`,
      { headers },
    )
    versionDetailHttp = response.status
    if (response.ok) {
      const body = await response.json()
      const data = body?.data ?? {}
      versionDetailKeys = Object.keys(data)
      yaml = data?.yamlPreview ?? ""
    }
  }

  const activeRuns = (Array.isArray(activeBody?.data) ? activeBody.data : [])
    .filter((run) => run.taskId === id)

  // 只取判断需要的行：启动模式决定"会不会重跑全量"
  const startupLine = (yaml.match(/(?:scan\.)?startup\.mode\s*:\s*\S+/) ?? [])[0] ?? ""
  const sinkLines = yaml.split("\n")
    .map((line) => line.trim())
    .filter((line) => line.startsWith("sink.") || line.includes("sink."))
    .slice(0, 6)

  // YAML 结构（脱敏后再外带）：先按 `password`/`user`/`jdbc` 等敏感键做掩码，
  // 再只保留结构键。目的是回答"启动会不会重跑全量"，不需要把整份配置搬出来。
  const sensitive = /(password|passwd|pwd|user|username|jdbc\.url|hostname|host)/i
  const maskedYaml = yaml.split("\n").map((line) => {
    const trimmed = line.trim()
    if (!trimmed || trimmed.startsWith("#")) return ""
    if (sensitive.test(trimmed)) {
      const key = trimmed.split(":")[0]
      return `  ${key}: ***`
    }
    return line
  }).filter(Boolean).join("\n")

  return {
    id,
    name: detail?.name ?? "",
    parallelism: detail?.parallelism ?? null,
    serverId: detail?.serverId ?? null,
    sequenceColumn: detail?.sequenceColumn ?? null,
    partialColumnUpdate: detail?.partialColumnUpdate ?? null,
    tables: (detail?.tables ?? []).map((table) => ({
      source: table.sourceTable,
      sink: table.sinkTable,
      columns: (table.columns ?? []).length,
    })),
    latestVersion: latest?.version ?? null,
    versionDetailHttp,
    versionDetailKeys,
    yamlLength: yaml.length,
    startupMode: startupLine || "(YAML 里没找到 scan.startup.mode)",
    willResnapshot: /startup\.mode\s*:\s*initial/.test(yaml),
    activeRuns: activeRuns.map((run) => ({ id: run.id, status: run.status })),
    // 最近几条运行：判断"启动到底走到哪一步了"（SUBMITTING 卡住 / FAILED 有原因 / 已 RUNNING）
    recentRuns: (Array.isArray(runsBody?.data) ? runsBody.data : []).slice(0, 5).map((run) => ({
      id: run.id,
      status: run.status,
      trigger: run.trigger,
      jobId: run.jobId ?? null,
      createdAt: run.createdAt,
      startedAt: run.startedAt ?? null,
      endedAt: run.endedAt ?? null,
      message: run.message ?? null,
    })),
    sinkHints: sinkLines,
    // 引擎没配置时"启动"根本走不到 RUNNING，R1 会因此失败——先看清楚，别把环境问题当功能问题
    engine: capacityBody?.data
      ? {
          configured: capacityBody.data.configured,
          slotsTotal: capacityBody.data.slotsTotal,
          slotsAvailable: capacityBody.data.slotsAvailable,
          slotsInUse: capacityBody.data.slotsInUse,
          queuedRuns: capacityBody.data.queuedRuns,
          message: capacityBody.data.message,
        }
      : { error: "capacity 接口不可读", httpStatus: capacityBody?.httpStatus ?? null },
    yamlMasked: maskedYaml,
  }
}, TASK_ID)

console.log(JSON.stringify(info, null, 2))
