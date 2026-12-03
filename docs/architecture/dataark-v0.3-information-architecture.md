# DataArk V0.3.0 信息架构与路由映射

> 版本：V0.3.0　｜　基线：V0.2.0 六个页面　｜　原则：只整理信息架构，不改同步执行语义

## 1. 一级导航（恰为五项）

| 一级入口 | 路径 | 说明 |
|---|---|---|
| 运行总览 | `/overview` | **默认首页**（`/` 重定向到这里） |
| 同步任务 | `/tasks` | 列表；详情见 `/tasks/:id` |
| 数据源 | `/datasources` | 原「数据源管理」 |
| Kettle 迁移 | `/migration` | 原「Kettle 迁移」 |
| 运维中心 | `/ops/environment` | 含运行环境 / 运行日志 / 审计日志三个子页 |

顶栏只保留：品牌、五个入口、主题开关、用户与退出。版本号从顶栏移除（仅在登录页显示 `v<版本>`），Java/Profile/启动信息移入运维中心「技术信息」。

## 2. 页面 / 旧路由 → 新路由映射

| V0.2.0 页面（旧路由） | V0.3.0 归属 | 新路由 | 兼容方式 |
|---|---|---|---|
| 环境自检（`/`） | 运维中心 → 运行环境 | `/ops/environment` | `/` → `/overview`；环境自检内容并入运行环境 |
| 同步任务（`/tasks`） | 同步任务 | `/tasks` | 路径不变 |
| —（新增） | 同步任务 → 任务详情 | `/tasks/:id` | 新增 |
| 数据源管理（`/datasources`） | 数据源 | `/datasources` | 路径不变 |
| 数据浏览（`/datasources/:id/browse`） | 数据源 | 同路径 | 路径不变 |
| Kettle 迁移（`/migrations`） | Kettle 迁移 | `/migration` | `/migrations` → `/migration`（redirect） |
| 引擎设置（`/settings`） | 运维中心 → 运行环境 | `/ops/environment` | `/settings` → `/ops/environment`（redirect） |
| 审计日志（`/audit`） | 运维中心 → 审计日志 | `/ops/audit` | `/audit` → `/ops/audit`（redirect） |
| —（新增） | 运维中心 → 运行日志 | `/ops/logs` | 新增 |
| — | 运维中心根 | `/ops` | → `/ops/environment` |
| 未知路径 | 运行总览 | `/overview` | catch-all redirect（不留白屏） |

路由实现见 `frontend/src/router/index.ts`；回归用例见 `frontend/tests/router-v030.spec.ts`（8 个用例覆盖五项入口、四类旧地址、未登录跳转、未知路径、非管理员访问审计）。

### 权限相关
- 所有业务页要求登录（`meta.public` 之外一律拦截）。
- 审计页声明 `meta.adminOnly`，非 ADMIN 直接回总览——避免"点进去吃 403"。
- 后端仍是唯一鉴权防线；前端守卫只影响体验。

## 3. 页面 → 数据来源映射

| 页面 | 数据来源 | 说明 |
|---|---|---|
| 运行总览 | `GET /api/v1/overview/summary?window=24h` | 新增只读聚合（见 `overview-metrics.md`） |
| 同步任务列表 | `GET /api/v1/tasks` + `GET /api/v1/runs/active` | 沿用 |
| 任务详情 | `GET /api/v1/tasks/{id}`、`/tasks/{id}/runs`、`/tasks/{id}/backfills`、`/tasks/{id}/reconciliations`、`/tasks/{id}/versions` | 全部沿用既有接口，不新增写接口 |
| 运行环境 | `GET /api/v1/health`、`GET /api/v1/engine/settings`（含集群容量）、`PUT /api/v1/engine/settings` | 沿用；写入仍仅 ADMIN |
| 运行日志 | `GET /api/v1/runs?limit=&status=&taskId=` | 新增只读列表 |
| 审计日志 | `GET /api/v1/audit-logs`、`/audit-logs/actions` | 沿用，仅 ADMIN |
| 数据源 | `GET /api/v1/datasources`、`POST /datasources/{id}/test` | 沿用 |
| Kettle 迁移 | `POST /api/v1/migrations`、`GET /api/v1/migrations`、`GET /api/v1/migrations/{id}` | 沿用 |

## 4. 组件复用

| 组件 | 复用位置 |
|---|---|
| `HealthPanel` | 运维中心 → 运行环境 |
| `EngineSettingsView` | 运维中心 → 运行环境（集群容量只读 + 准入策略可编辑） |
| `OpsTabs` | 运维中心三个子页（含 ADMIN 才显示的审计页签） |
| `TaskRunsDialog` / `BackfillDialog` / `ReconcileDialog` / `TaskVersionsDialog` / `TaskEditDialog` | 任务详情五个标签页内的动作入口——**动作逻辑与 V0.2.0 完全一致** |
| `QueryResultGrid` / `TableSchemaDialog` | 数据浏览与结构查看（未改动语义） |

## 5. 与 V0.2.0 的行为差异（仅呈现层）

1. 默认落点从"环境自检"变为"运行总览"。
2. 环境自检的交付清单/里程碑文案不再出现在任何页面（研发信息不入业务页）。
3. 审计日志从一级入口降为运维中心子页，表格只留摘要，完整内容在抽屉中查看。
4. 任务列表的操作仍保留（见 `changes/v0.3.0.md` 的"已知偏差"），任务详情提供第二个入口。
