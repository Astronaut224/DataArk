// 载数方舟——本地全栈的演示数据播种（由 loop-stack.sh seed 调用）
//
// 为什么单独一个 node 脚本：建数据源/任务要走平台 API，涉及登录 token、
// JSON 组装与"已存在就复用"的判断，用 bash + curl 拼这些既难读也容易错。
//
// 幂等：同名数据源/任务已存在就复用，不重复创建；重复执行安全。
import fs from "node:fs";

const PORT = process.env.DATAARK_LOOP_SEED_PORT || "8081";
const PWD_FILE = process.env.DATAARK_LOOP_SEED_PWD_FILE;
const MYSQL_APP_PASSWORD = process.env.DATAARK_LOOP_SEED_MYSQL_APP_PASSWORD;
const DORIS_PASSWORD = process.env.DATAARK_LOOP_SEED_DORIS_PASSWORD;
const START = process.env.DATAARK_LOOP_SEED_START === "1";
const BASE = `http://127.0.0.1:${PORT}`;

/** 容器网络内的地址：平台容器与 MySQL/Doris 同网，用服务名而不是 127.0.0.1。 */
const MYSQL_HOST = process.env.DATAARK_LOOP_SEED_MYSQL_HOST || "mysql";
const MYSQL_PORT = Number(process.env.DATAARK_LOOP_SEED_MYSQL_PORT || 3306);
const DORIS_HOST = process.env.DATAARK_LOOP_SEED_DORIS_HOST || "doris-fe";
const DORIS_PORT = Number(process.env.DATAARK_LOOP_SEED_DORIS_PORT || 9030);
const DORIS_HTTP_PORT = Number(process.env.DATAARK_LOOP_SEED_DORIS_HTTP_PORT || 8030);
// 专用账号（只授权演示库），不用 root：这版 Doris 的 SET PASSWORD 对 root 不生效，
// 而且最小权限本身就更合适（RUNBOOK §6.5.5）
const DORIS_USER = process.env.DATAARK_LOOP_SEED_DORIS_USER || "dataark";

if (!PWD_FILE || !MYSQL_APP_PASSWORD || !DORIS_PASSWORD) {
  console.error("[seed] 缺少环境变量，请通过 loop-stack.sh seed 执行");
  process.exit(1);
}

async function api(path, { method = "GET", token, body } = {}) {
  const res = await fetch(BASE + path, {
    method,
    headers: {
      "Content-Type": "application/json",
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
  });
  const text = await res.text();
  let json = null;
  try { json = JSON.parse(text); } catch { /* 非 JSON 时保留原文用于报错 */ }
  return { status: res.status, json, text };
}

const adminPassword = fs.readFileSync(PWD_FILE, "utf8").trim();
const login = await api("/api/v1/auth/login", {
  method: "POST",
  body: { username: "admin", password: adminPassword },
});
if (login.status !== 200) {
  console.error(`[seed] 管理员登录失败（HTTP ${login.status}）：${login.text.slice(0, 200)}`);
  process.exit(1);
}
const token = login.json.data.token;
console.log("[seed] 已登录 admin");

const existing = await api("/api/v1/datasources", { token });
const byName = new Map((existing.json?.data || []).map((d) => [d.name, d]));

async function ensureDatasource(name, payload) {
  const found = byName.get(name);
  if (found) {
    // 已存在时只对齐连接信息：口令留空 = 保持原值（后端契约）
    const updated = await api(`/api/v1/datasources/${found.id}`, {
      method: "PUT", token, body: { ...payload, password: "" },
    });
    console.log(`[seed] 数据源 ${name} 已存在，已对齐连接信息（HTTP ${updated.status}）`);
    return found.id;
  }
  const created = await api("/api/v1/datasources", { method: "POST", token, body: payload });
  if (created.status !== 201 && created.status !== 200) {
    console.error(`[seed] 创建数据源 ${name} 失败：${created.text.slice(0, 300)}`);
    process.exit(1);
  }
  console.log(`[seed] 数据源 ${name} 创建成功`);
  return created.json.data.id;
}

const mysqlId = await ensureDatasource("loop-mysql-源", {
  name: "loop-mysql-源",
  type: "MYSQL",
  host: MYSQL_HOST,
  port: MYSQL_PORT,
  database: "ark_demo",
  username: "dataark",
  password: MYSQL_APP_PASSWORD,
  description: "本地全栈：MySQL 8.0（binlog ROW），由 loop-stack.sh 创建",
});

const dorisId = await ensureDatasource("loop-doris-目标", {
  name: "loop-doris-目标",
  type: "DORIS",
  host: DORIS_HOST,
  port: DORIS_PORT,
  httpPort: DORIS_HTTP_PORT,
  database: "ark_demo",
  username: DORIS_USER,
  password: DORIS_PASSWORD,
  description: "本地全栈：Doris 3.1.4（FE+BE），由 loop-stack.sh 创建",
});

// 连接测试：失败也要如实报出来，而不是"种子跑完就当环境可用"
for (const [label, id] of [["MySQL", mysqlId], ["Doris", dorisId]]) {
  const tested = await api(`/api/v1/datasources/${id}/test`, { method: "POST", token, body: {} });
  const data = tested.json?.data;
  const steps = (data?.steps || []).map((s) => `${s.status}:${s.name}`).join(" / ");
  console.log(`[seed] ${label} 连接测试：${data?.success ? "通过" : "失败"}（${data?.summary || ""}）[${steps}]`);
  if (!data?.success) {
    console.error("[seed] 连接测试未通过，先修环境再建任务");
    process.exit(1);
  }
}

// 任务：显式列映射（与 UI 建任务的行为一致），避免走"全列直通"的特殊分支
const tasks = await api("/api/v1/tasks", { token });
let task = (tasks.json?.data || []).find((t) => t.name === "loop-orders-cdc");
if (!task) {
  const columns = ["id", "user_name", "amount", "updated_at"]
    .map((c) => ({ sourceColumn: c, sinkColumn: c }));
  const created = await api("/api/v1/tasks", {
    method: "POST", token,
    body: {
      name: "loop-orders-cdc",
      description: "本地全栈演示：MySQL ark_demo.orders → Doris ark_demo.orders",
      sourceDatasourceId: mysqlId,
      sinkDatasourceId: dorisId,
      tables: [{ sourceTable: "ark_demo.orders", sinkTable: "ark_demo.orders", columns }],
    },
  });
  if (created.status !== 201 && created.status !== 200) {
    console.error(`[seed] 创建任务失败：${created.text.slice(0, 300)}`);
    process.exit(1);
  }
  task = created.json.data;
  console.log(`[seed] 任务 loop-orders-cdc 创建成功（v${task.currentVersion}）`);
} else {
  console.log(`[seed] 任务 loop-orders-cdc 已存在（v${task.currentVersion}）`);
}

const validated = await api(`/api/v1/tasks/${task.id}/validate`, { method: "POST", token });
console.log(`[seed] 任务试校验：${validated.json?.data?.valid ? "通过" : "未通过"}`);

if (!START) {
  console.log("[seed] 未启动同步（如需启动：bash deploy/scripts/loop-stack.sh seed --start）");
  process.exit(0);
}

const submit = await api(`/api/v1/tasks/${task.id}/submit`, { method: "POST", token, body: {} });
if (submit.status >= 300) {
  console.error(`[seed] 启动失败（HTTP ${submit.status}）：${submit.text.slice(0, 400)}`);
  process.exit(1);
}
let run = submit.json.data;
console.log(`[seed] 已提交 run=${run.id} status=${run.status} jobId=${run.jobId || "-"}`);
for (let i = 1; i <= 24; i++) {
  await new Promise((r) => setTimeout(r, 5000));
  const refreshed = await api(`/api/v1/runs/${run.id}/refresh`, { method: "POST", token });
  run = refreshed.json?.data || run;
  if (["RUNNING", "FAILED", "STOPPED"].includes(run.status)) break;
}
console.log(`[seed] 最终状态：${run.status}${run.jobId ? `（jobId=${run.jobId}）` : ""}`);
if (run.status !== "RUNNING") {
  console.error(`[seed] 作业未进入 RUNNING：${String(run.message || "").slice(0, 300)}`);
  process.exit(1);
}
