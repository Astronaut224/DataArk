#!/usr/bin/env node
/**
 * 前端浏览器验证用的**桩 API**（仅本地验证，不入生产链路）。
 *
 * 为什么需要它：ETL 的校验接口会真实读源表/目标表结构（MySQL/Doris），
 * 本机没有这两个库；而这次要验证的是**前端行为**（配置、校验展示、保存后恢复、
 * 开关语义），不是后端语义——后端语义由 669 例后端测试与真机脚本覆盖。
 *
 * 所以：真实 Chromium + 真实前端构建产物 + 桩 API。文档里必须这样写，不能含糊成"端到端打通"。
 */
import http from 'node:http'

const PORT = Number(process.env.STUB_PORT || 8081)
const tasks = new Map()
let seq = 1

const U = { id: "u-admin", username: "admin", displayName: "管理员", role: "ADMIN", enabled: true, source: "MANUAL" }

const datasources = [
  { id: 'src-mysql', name: '订单库（MySQL）', type: 'MYSQL', host: 'mysql.local', port: 3306,
    database: 'shop', username: 'reader', status: 'OK', hasPassword: true, secretConfigured: true,
    configVersion: 1, createdAt: '2026-01-01T00:00:00Z', updatedAt: '2026-01-01T00:00:00Z' },
  { id: 'sink-doris', name: '数仓（Doris）', type: 'DORIS', host: 'doris.local', port: 9030,
    httpPort: 8030, database: 'ods', username: 'root', status: 'OK', hasPassword: true,
    secretConfigured: true, configVersion: 1, createdAt: '2026-01-01T00:00:00Z', updatedAt: '2026-01-01T00:00:00Z' },
]

const sourceColumns = [
  { name: 'id', dataType: 'bigint', nullable: false, columnKey: 'PRI', position: 1 },
  { name: 'qty', dataType: 'int', nullable: false, position: 2 },
  { name: 'amount', dataType: 'decimal(12,4)', nullable: false, position: 3 },
  { name: 's1', dataType: 'varchar(16)', nullable: false, position: 4 },
]

const sinkColumns = [
  { name: 'id', dataType: 'bigint', nullable: false, columnKey: 'PRI', position: 1 },
  { name: 'qty', dataType: 'int', nullable: false, position: 2 },
  { name: 'c_amount', dataType: 'decimal(20,6)', nullable: true, position: 3 },
]

const capabilities = {
  enabled: true,
  functions: [
    { name: 'ROUND', arity: 2, arguments: ['NUMERIC', 'NON_NEGATIVE_INTEGER_LITERAL'] },
    { name: 'UPPER', arity: 1, arguments: ['STRING'] },
  ],
  types: ['INT', 'BIGINT', 'DECIMAL(p,s)', 'VARCHAR(n)'],
  limits: { decimalPrecision: 38, roundScale: 18, astVersion: 1, sampleRows: 20 },
  forbidden: [
    { code: 'F1', text: '子查询、JOIN、窗口函数、聚合、正则、日期函数' },
    { code: 'F2', text: 'IN / NOT IN 列表（引擎侧编译会失败）' },
    { code: 'F3', text: '可空字段参与算术（NULL 参与运算会让作业崩溃）' },
    { code: 'F4', text: '裸除法（必须写成 ROUND(a / b, n)）' },
    { code: 'F5', text: '数值转字符串 CAST（两侧格式化规则不同）' },
    { code: 'F6', text: '过滤条件引用计算列（当前仅支持源表字段）' },
  ],
}

// 运维中心 → 功能开关（ADR-0066）。仅本地浏览器验证用：真实语义由后端 FeatureSwitchApiTest 覆盖。
const featureSwitches = [{
  key: 'flink-sql',
  name: 'Flink SQL 流式任务',
  description: '开启后，同步任务页显示「Flink SQL 流式」页签，可新建、编辑、查看版本并运行 mysql-cdc → Flink SQL → Doris 任务。',
  effectHint: '关闭时入口隐藏，/api/v1/flink-sql/** 返回 403；已运行的作业不会被自动终止。配置文件 dataark.flink-sql.enabled 只作为默认值。',
  enabled: false,
  defaultEnabled: false,
  overridden: false,
  updatedBy: null,
  updatedAt: null,
}]

/** 极简表达式渲染：只覆盖验证用到的几种形态（真实渲染在服务端）。 */
function render(node, dialect) {
  if (!node) return ''
  const q = (name) => (dialect === 'mysql' ? `\`${name}\`` : name)
  switch (node.type) {
    case 'column':
      return q(node.name)
    case 'literal':
      return node.kind === 'text' ? `'${node.value}'` : node.value
    case 'cast': {
      const inner = render(node.operand, dialect)
      const target = node.target === 'DECIMAL'
        ? `DECIMAL(${node.precision ?? 12},${node.scale ?? 4})`
        : node.target === 'VARCHAR'
          ? (dialect === 'mysql' ? `CHAR(${node.length ?? 32})` : `VARCHAR(${node.length ?? 32})`)
          : (node.target === 'BIGINT' || node.target === 'INT') && dialect === 'mysql' ? 'SIGNED' : node.target
      return `CAST(${inner} AS ${target})`
    }
    case 'call':
      return `${node.function}(${node.arguments.map((a) => render(a, dialect)).join(', ')})`
    case 'binary': {
      const symbol = {
        ADD: '+', SUBTRACT: '-', MULTIPLY: '*', DIVIDE: '/', EQ: '=', NE: '<>',
        LT: '<', LE: '<=', GT: '>', GE: '>=', AND: 'AND', OR: 'OR',
      }[node.operator]
      return `(${render(node.left, dialect)} ${symbol} ${render(node.right, dialect)})`
    }
    case 'case':
      return 'CASE'
    default:
      return ''
  }
}

function inferType(node) {
  if (!node) return 'STRING'
  if (node.type === 'column') return node.name === 'qty' ? 'INT' : node.name === 's1' ? 'VARCHAR(16)' : 'DECIMAL(12,4)'
  if (node.type === 'literal') return node.kind === 'text' ? 'VARCHAR(16)' : 'INT'
  if (node.type === 'cast') {
    if (node.target === 'DECIMAL') return `DECIMAL(${node.precision ?? 12},${node.scale ?? 4})`
    if (node.target === 'VARCHAR') return `VARCHAR(${node.length ?? 32})`
    return node.target
  }
  if (node.type === 'call') {
    if (node.function === 'UPPER') return 'VARCHAR(16)'
    const inner = inferType(node.arguments[0])
    const scale = Number(node.arguments[1]?.value ?? 2)
    const match = /DECIMAL\((\d+),(\d+)\)/.exec(inner)
    if (match) return `DECIMAL(${Number(match[1])},${scale})`
    return `DECIMAL(20,${scale})`
  }
  if (node.type === 'binary') {
    if (['GT', 'GE', 'LT', 'LE', 'EQ', 'NE', 'AND', 'OR'].includes(node.operator)) return 'BOOLEAN'
    return 'DECIMAL(20,6)'
  }
  return 'STRING'
}

/** 校验：覆盖"通过 / 可修复错误 / L4 不可用"三种可见状态。 */
function validate(payload) {
  const problems = []
  const columns = []
  for (const column of payload.computedColumns ?? []) {
    const expression = column.expression
    // 裸除法 → E120
    if (expression?.type === 'binary' && expression.operator === 'DIVIDE') {
      problems.push({
        code: 'E120', field: column.sinkColumn,
        message: '裸除法两侧的 scale 与 MySQL 不一致；请写成 ROUND(被除数 / 除数, n)',
        suggestion: '写成 ROUND(被除数 / 除数, 小数位)，例如 ROUND(amount / rate, 2)',
      })
      continue
    }
    // 过滤引用计算列 → E310（这里按 filter 处理，不在此分支）
    columns.push({
      sinkColumn: column.sinkColumn,
      cdcText: render(expression, 'cdc'),
      mysqlText: render(expression, 'mysql'),
      type: inferType(expression),
      nullable: false,
    })
  }
  const computedNames = new Set((payload.computedColumns ?? []).map((c) => c.sinkColumn))
  const filterNames = []
  const collect = (node) => {
    if (!node) return
    if (node.type === 'column') filterNames.push(node.name)
    if (node.type === 'binary') { collect(node.left); collect(node.right) }
    if (node.type === 'cast') collect(node.operand)
    if (node.type === 'call') node.arguments.forEach(collect)
  }
  collect(payload.filter?.expression)
  const hits = filterNames.filter((name) => computedNames.has(name))
  if (hits.length) {
    problems.push({
      code: 'E310', field: 'filter',
      message: `过滤条件引用了计算列 ${JSON.stringify(hits)}：当前版本过滤条件仅支持引用源表字段，暂不支持引用计算列（这是 DataArk 当前的产品功能边界，不是 Flink CDC 引擎限制）`,
      suggestion: '过滤条件改用源表字段；引用计算列的能力尚未开放',
    })
  }

  const l4Unavailable = process.env.STUB_L4_UNAVAILABLE === '1'
  const l4 = l4Unavailable
    ? { available: false, compiled: false, detail: '未配置 CDC 依赖目录' }
    : { available: true, compiled: problems.length === 0, detail: '' }
  const status = problems.length ? 'FAILED' : l4Unavailable ? 'L4_UNAVAILABLE' : 'PASSED'

  const stages = [
    { name: 'static', executed: true, passed: problems.length === 0,
      detail: problems.length ? `存在 ${problems.length} 个静态校验问题` : '类型与白名单校验通过' },
    { name: 'compile', executed: !l4Unavailable, passed: !l4Unavailable && problems.length === 0,
      detail: l4Unavailable ? 'L4 不可用：未配置 CDC 依赖目录' : 'CDC 编译校验通过' },
  ]

  let trial = null
  if (payload.sampleTrial && problems.length === 0) {
    const rows = [
      { source: { amount: '10.5000', qty: 10 }, computed: { c_amount: '5.250000' }, filterPassed: true },
      { source: { amount: '2.5000', qty: -7 }, computed: { c_amount: '1.250000' }, filterPassed: false },
    ]
    trial = {
      sourceColumns: ['amount', 'qty'],
      computedColumns: columns.map((c) => c.sinkColumn),
      rows, truncated: false,
      warnings: ['样本中有 1 行不会通过过滤条件：它们不会写入目标表'],
    }
    stages.push({ name: 'trial', executed: true, passed: true, detail: `已执行样本试算（${rows.length} 行）` })
  }

  return {
    status, stages, problems, columns,
    filter: payload.filter?.expression
      ? { cdcText: render(payload.filter.expression, 'cdc'), mysqlText: render(payload.filter.expression, 'mysql') }
      : null,
    l4, trial,
  }
}

function send(res, status, data) {
  const body = JSON.stringify({ code: status < 400 ? 'OK' : 'ERROR', message: status < 400 ? 'ok' : 'error', data, traceId: 'stub' })
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' })
  res.end(body)
}

const server = http.createServer((req, res) => {
  let raw = ''
  req.on('data', (chunk) => { raw += chunk })
  req.on('end', () => {
    const url = new URL(req.url, 'http://localhost')
    const path = url.pathname.replace(/^\/api/, '')
    const body = raw ? JSON.parse(raw) : {}
    const method = req.method

    // 开关：STUB_ETL_DISABLED=1 时验证"ETL 未启用"分支
    if (path.startsWith('/v1/etl')) {
      if (process.env.STUB_ETL_DISABLED === '1') {
        res.writeHead(403, { 'Content-Type': 'application/json' })
        res.end(JSON.stringify({ code: 'ETL_DISABLED', message: '本环境未启用 ETL 能力（dataark.etl.enabled=false）', traceId: 'stub' }))
        return
      }
      if (path === '/v1/etl/capabilities') return send(res, 200, capabilities)
      if (path === '/v1/etl/validate') return send(res, 200, validate(body))
    }
    if (path === '/v1/auth/login') {
      return send(res, 200, { token: 'stub-token', expiresAt: '2099-01-01T00:00:00Z', user: U })
    }
    if (path === '/v1/auth/me') return send(res, 200, { username: 'admin', role: 'ADMIN' })
    if (path === '/v1/features' && method === 'GET') return send(res, 200, featureSwitches)
    if (/^\/v1\/features\/[^/]+$/.test(path) && method === 'PUT') {
      const key = path.split('/').pop()
      const item = featureSwitches.find((feature) => feature.key === key)
      if (!item) {
        res.writeHead(404, { 'Content-Type': 'application/json; charset=utf-8' })
        res.end(JSON.stringify({ code: 'FEATURE_NOT_FOUND', message: `未知功能开关：${key}`, traceId: 'stub' }))
        return
      }
      item.enabled = body.enabled === true
      item.overridden = item.enabled !== item.defaultEnabled
      item.updatedBy = item.overridden ? 'admin' : null
      item.updatedAt = item.overridden ? new Date().toISOString() : null
      return send(res, 200, item)
    }
    if (path === '/v1/flink-sql/capabilities' && method === 'GET') {
      if (!featureSwitches[0].enabled) {
        res.writeHead(403, { 'Content-Type': 'application/json; charset=utf-8' })
        res.end(JSON.stringify({
          code: 'FLINK_SQL_DISABLED',
          message: '本环境未启用 Flink SQL 流式任务能力：请联系管理员在「运维中心 → 功能开关」开启',
          traceId: 'stub',
        }))
        return
      }
      return send(res, 200, {
        enabled: true,
        functions: [],
        types: ['INT', 'BIGINT', 'DECIMAL(p,s)', 'VARCHAR(n)'],
        limits: {},
        forbidden: [],
      })
    }
    if (path === '/v1/health') return send(res, 200, { status: 'UP', version: 'stub' })
    if (path === '/v1/datasources') return send(res, 200, datasources)
    if (/^\/v1\/datasources\/[^/]+\/tables$/.test(path)) {
      const isSink = path.includes('sink-doris')
      return send(res, 200, [{ name: isSink ? 'orders' : 'orders', type: 'BASE TABLE' }])
    }
    if (path === '/v1/datasources/schema' || /^\/v1\/datasources\/[^/]+\/schema$/.test(path)) {
      const isSink = path.includes('sink-doris')
      return send(res, 200, {
        database: isSink ? 'ods' : 'shop', table: 'orders',
        columns: isSink ? sinkColumns : sourceColumns,
      })
    }
    if (path === '/v1/tasks/server-ids') return send(res, 200, [])
    if (path === '/v1/tasks/checkpoint-alerts') return send(res, 200, [])
    if (path === '/v1/engine/capacity') return send(res, 200, { maxParallelism: 8, slotsTotal: 8, slotsFree: 8 })
    if (path === '/v1/runs/active') return send(res, 200, [])
    if (path === '/v1/tasks' && method === 'GET') return send(res, 200, [...tasks.values()])
    if (path === '/v1/tasks' && method === 'POST') {
      const id = `t-stub-${seq++}`
      const task = {
        id, name: body.name, description: body.description ?? '',
        status: 'DISABLED',
        source: { id: body.sourceDatasourceId, name: '订单库（MySQL）' },
        sink: { id: body.sinkDatasourceId, name: '数仓（Doris）' },
        parallelism: body.parallelism ?? 1, schemaChangeBehavior: body.schemaChangeBehavior ?? 'lenient',
        serverId: body.serverId ?? '', currentVersion: 1,
        etlEnabled: body.etlEnabled === true,
        tables: body.tables ?? [],
        createdAt: '2026-01-01T00:00:00Z', updatedAt: '2026-01-01T00:00:00Z',
      }
      tasks.set(id, task)
      return send(res, 201, task)
    }
    if (/^\/v1\/tasks\/[^/]+$/.test(path) && method === 'GET') {
      const id = path.split('/')[3]
      const task = tasks.get(id)
      return task ? send(res, 200, task) : send(res, 404, null)
    }
    if (/^\/v1\/tasks\/[^/]+$/.test(path) && method === 'PUT') {
      const id = path.split('/')[3]
      const existing = tasks.get(id)
      if (!existing) return send(res, 404, null)
      const next = {
        ...existing, name: body.name, tables: body.tables ?? [],
        etlEnabled: body.etlEnabled === true,
        currentVersion: (existing.currentVersion ?? 1) + 1,
      }
      tasks.set(id, next)
      return send(res, 200, next)
    }
    if (/^\/v1\/tasks\/[^/]+\/versions/.test(path)) return send(res, 200, [])
    if (/^\/v1\/tasks\/[^/]+\/validate$/.test(path)) return send(res, 200, { valid: true, problems: [] })
    return send(res, 404, null)
  })
})

server.listen(PORT, '127.0.0.1', () => {
  console.log(`stub api listening on http://127.0.0.1:${PORT}`)
})
