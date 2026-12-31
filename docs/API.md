# 载数方舟（DataArk）API 契约说明（V1.0 / T001–T011 + B 系列）

> 契约文件：`docs/openapi/dataark-api-v1.yaml`（机器可读，唯一事实来源）
> 本文说明调用约定与当前已实现接口；后续接口按里程碑追加，**未实现的接口不出现在契约文件中**。
>
> **维护规则（B63）**：新增或变更接口必须**同时**改本文与 OpenAPI 文件。
> `OpenApiContractTest` 会双向校验「控制器有 → 契约必须有」与「契约有 → 控制器必须有」，
> 只改一处会直接构建失败（见 [ADR-0034](ADR/ADR-0034-doc-and-contract-sync.md)）。

最后更新：2026-11-25（B29：新增多余键修复接口 §10.12）

## 0. 鉴权（B12，所有接口的前提）

除以下三个接口外，所有 `/api/v1/**` 都需要请求头 `Authorization: Bearer <token>`：

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/health` | 健康检查（公开，供探活） |
| POST | `/api/v1/auth/login` | 登录，返回 token |
| POST | `/api/v1/auth/sso/exchange` | 统一登录换票（公开；见 §0.5） |

> 白名单是**精确路径**匹配：新增公开接口只放行它自己，不要放行整个前缀
> （`AuthFilter.isPublic` 用前缀匹配，放行 `/api/v1/auth/sso` 会把管理接口一起放开）。

### 0.1 登录与登出

```http
POST /api/v1/auth/login
Content-Type: application/json

{ "username": "admin", "password": "..." }
```

```json
{ "code": "OK", "message": "ok",
  "data": { "token": "<64 字符随机串>", "expiresAt": "2026-11-25T07:00:00Z",
            "user": { "id": "usr_x", "username": "admin", "role": "ADMIN", "enabled": true } },
  "traceId": "..." }
```

| 接口 | 说明 |
|---|---|
| `POST /auth/logout` | 撤销当前 token（**服务端立即失效**，不是客户端删一删） |
| `GET /auth/me` | 当前用户（前端判断登录态） |
| `POST /auth/password` | 改自己密码；成功后该用户全部会话失效，需重新登录 |
| `GET /auth/users` | 用户列表（仅 ADMIN） |
| `POST /auth/users` | 新建用户（仅 ADMIN） |
| `PATCH /auth/users/{id}` | 改显示名/角色/启停/**是否允许统一登录**（仅 ADMIN；见 §0.6） |
| `POST /auth/users/{id}/password` | 管理员重置他人密码（仅 ADMIN），成功后该用户全部会话失效 |
| `GET /auth/sso/setting` | 读取统一登录设置（仅 ADMIN；见 §0.7） |
| `PUT /auth/sso/setting` | 保存统一登录设置（仅 ADMIN，保存即生效） |

### 0.2 错误语义

| 状态 | 错误码 | 场景 |
|---|---|---|
| 401 | `UNAUTHORIZED` | 未登录、token 无效/过期、用户名或密码不正确 |
| 403 | `FORBIDDEN` | 角色不足（VIEWER 写操作、非 ADMIN 管用户）、账号被停用或锁定 |

**账号枚举防护**：用户不存在与密码错误返回**同一条文案**「用户名或密码不正确」。
**失败锁定**：连续 5 次失败锁定 15 分钟（403，提示剩余分钟数）。

### 0.3 角色

| 角色 | 读 | 写（建/改/删/启停/补数/核对） | 管理用户 |
|---|---|---|---|
| ADMIN | ✅ | ✅ | ✅ |
| OPERATOR | ✅ | ✅ | ❌ |
| VIEWER | ✅ | ❌ | ❌ |

`/auth/**` 下的自助接口（登出、改自己密码、查自己）不受「写操作需 OPERATOR」限制。

### 0.4 会话生命周期

- 有效期 **12 小时**（固定，不支持滑动续期，见 B38）；
- 存在**服务端内存**：重启即全部失效；多实例部署需换共享存储（B37）；
- 单用户最多保留 10 个并发会话，超出时踢掉最早的。

### 0.5 统一登录（SSO）换票（ADR-0058）

用户在外部身份源点击本系统入口后，身份源把浏览器带到这里，**前端落地页**再调用本接口：

```http
POST /api/v1/auth/sso/exchange      # 公开，无需 token
Content-Type: application/json

{ "ticket": "<身份源签发的一次性票据>" }
```

```json
{ "code": "OK", "message": "ok",
  "data": { "token": "<64 字符随机串>", "expiresAt": "2026-12-10T07:00:00Z",
            "user": { "id": "usr_x", "username": "zhangsan", "role": "VIEWER",
                      "enabled": true, "ssoLoginAllowed": true, "source": "sso" },
            "landingPath": "/overview" },
  "traceId": "..." }
```

`landingPath` 是**服务端归一化**后的站内路径（claims 里的 `landing_path` 不可信，一律过白名单校验）。
前端**只信这个值**，不要自己从 URL 参数决定跳转。

服务端行为：持共享密钥（PSK）向身份源 `POST <验票地址>` 换回身份断言 → 按
「白名单放行」规则映射本地账号 → 签发**与密码登录完全同构**的 token。

| 状态 | 错误码 | 场景 |
|---|---|---|
| 503 | `SSO_DISABLED` | 未启用或配置不完整（缺验票地址/PSK） |
| 429 | `SSO_RATE_LIMITED` | 触发限流（全局令牌桶；公开接口必须限流） |
| 400 | `SSO_TICKET_MISSING` | 请求体没有 ticket |
| 401 | `SSO_TICKET_INVALID` | 票据无效/过期/已消费 |
| 502 | `SSO_UPSTREAM_UNAVAILABLE` | 身份源不可达、超时（整请求 5 秒）或返回异常 |
| 403 | `SSO_LOGIN_NOT_ALLOWED` | **本地账号存在但未放行统一登录**（白名单闸门） |
| 403 | `SSO_USER_DISABLED` | 本地账号已停用 |
| 403 | `SSO_USER_NOT_PROVISIONED` | 本地无账号且未开启自动建号 |
| 403 | `SSO_USERNAME_INVALID` | 自动建号的用户名不符合规则（含审计保留字 `system`/`anonymous`） |
| 403 | `SSO_USERNAME_CONFLICT` | 建号撞唯一索引且重查仍不存在 |

> 安全要点：身份源认定的只是「你是谁」，**不决定你在本系统有什么权限**。
> 角色一律取本地账号的原值；未放行的账号（尤其是已有的 ADMIN/OPERATOR）不会被认领。

### 0.6 用户管理（ADMIN）

```http
PATCH /api/v1/auth/users/{id}
Content-Type: application/json

{ "displayName": "张三", "role": "OPERATOR", "enabled": true, "ssoLoginAllowed": false }
```

PATCH 语义：**只提交要改的字段**，未提交的保持不变。返回更新后的用户视图。

| 状态 | 错误码 | 场景 |
|---|---|---|
| 404 | `USER_NOT_FOUND` | 用户不存在 |
| 409 | `LAST_ADMIN_PROTECTED` | 停用/降级**最后一个可用的管理员**（否则没人能再管理系统） |
| 400 | `BAD_REQUEST` | 角色取值非法、显示名为空 |

停用账号会**立即撤销**该用户全部会话；管理员重置密码（`POST /auth/users/{id}/password`）同理。
每次变更逐项写审计：`USER_ROLE_CHANGED` / `USER_ENABLED_CHANGED` /
`SSO_LOGIN_ALLOWED_CHANGED` / `USER_DISPLAY_NAME_CHANGED` / `USER_PASSWORD_RESET`。

### 0.7 统一登录设置（ADMIN，保存即生效）

```http
GET  /api/v1/auth/sso/setting     # 读取当前生效配置（密钥只回"是否已配置"）
PUT  /api/v1/auth/sso/setting     # 保存，立即生效，不需要重启
```

```json
{ "code": "OK",
  "data": { "enabled": true, "verifyUrl": "http://<身份源>/api/sso/verify",
            "pskConfigured": true, "pskDecryptFailed": false,
            "autoProvision": true, "defaultLandingPath": "/overview",
            "source": "UI", "updatedBy": "admin", "updatedAt": "2026-12-10T02:00:00Z" },
  "traceId": "..." }
```

**配置优先级只有一条规则**：界面保存过就以界面为准，否则用环境变量。
判据是库里的 `sso_setting.ui_saved_at`（存在即"界面已接管"），**不是**"值是否等于默认值"——
后者会让"界面把开关关掉"被误判成"没配过"，回落环境变量又打开。`source` 字段直接告诉你当前属于哪种。

密钥三种语义（靠 `psk` 与 `clearPsk` 两个字段区分）：

| 请求 | 效果 |
|---|---|
| `psk` 非空 | 保存/轮换为该值（明文只收不还） |
| `psk` 留空、`clearPsk=false` | **保持原密钥**（界面上那句"留空保持"） |
| `clearPsk=true` | 清除密钥；此后 SSO 不可用（503），直到重新录入 |

`verifyUrl` 必须是 http(s) 绝对地址（否则 400）；`defaultLandingPath` 非法值会被归一化为 `/overview`。
每次保存写一条审计 `SSO_SETTING_SAVED`，detail 只记 `secret=set|rotated|kept|cleared|absent`，**不记密钥**。

### 0.8 运行时功能开关（ADMIN，立即生效，ADR-0066）

```http
GET  /api/v1/features              # 全部功能开关：生效值 + 配置默认 + 是否覆盖 + 最近修改
PUT  /api/v1/features/{key}        # 修改单个开关，body: {"enabled": true}；仅 ADMIN
```

运维中心 → 功能开关。当前登记的 key 有 `flink-sql`（Flink SQL 流式任务）与
`etl`（ETL 数据转换，CDC 任务）：

```json
{ "code": "OK",
  "data": [
    {
      "key": "flink-sql", "name": "Flink SQL 流式任务",
      "description": "开启后，同步任务页显示「Flink SQL 流式」页签……",
      "effectHint": "关闭时入口隐藏，/api/v1/flink-sql/** 返回 403；已运行的作业不会被自动终止……",
      "enabled": false, "defaultEnabled": false, "overridden": false,
      "updatedBy": null, "updatedAt": null
    },
    {
      "key": "etl", "name": "ETL 数据转换（CDC 任务）",
      "description": "开启后，CDC 任务的编辑表单开放 ETL 配置与校验……",
      "effectHint": "dataark.etl.enabled 只作为默认值；关闭不会自动终止已运行作业，也不会删除已保存的任务、版本或运行记录。",
      "enabled": false, "defaultEnabled": false, "overridden": false,
      "updatedBy": null, "updatedAt": null
    }
  ],
  "traceId": "..." }
```

**语义**（与引擎准入策略同构）：

- 配置文件（`dataark.flink-sql.enabled` / `dataark.etl.enabled`）只提供**默认值**；
- 与默认值不同的写入落库（`feature_switch`），**改回默认值 = 删除覆盖**，以后改 yml/环境变量仍生效；
- 修改后**下一次请求立即生效**，无需重启；不自动终止已运行作业；
- 读：所有登录用户可见；写：**仅 ADMIN**（`Role.canManageFeatures()`），写审计 `FEATURE_SWITCH_UPDATE`；
- 未知 key → `404 FEATURE_NOT_FOUND`；缺 `enabled` → `400 VALIDATION_FAILED`。
- ETL 开关的关闭语义：`/api/v1/etl/**` 返回 403 `ETL_DISABLED`；新建/修改带 ETL 配置的任务被拒绝；
  **修改当前版本已启用 ETL 的任务也被拒绝**（即使请求体去掉 ETL，避免静默生成“去 ETL”的新版本）。
  已保存 ETL 任务的读取、停止/取消、删除仍按既有生命周期规则可用；关闭不会自动终止运行中作业，
  也不是阻断提交/恢复/补数/核对的运行期 kill switch。

### 0.5 操作者归属（B41，ADR-0021）

写操作的审计行（`sync_audit_log.actor`）与任务版本（`sync_task_version.created_by`）
记录**真实操作者**，由服务端会话决定。

| `actor` 取值 | 含义 |
|---|---|
| `<用户名>` | 通过会话认证的真实用户 |
| `system` | 平台后台动作（调度/异步线程执行，无登录主体） |
| `anonymous` | 有请求但无可信身份（仅 `auth-disabled=true` 的开发/测试环境） |

- `actor` **只来自服务端会话**，不读任何请求头 —— 客户端无法伪造归属；
- `system` / `anonymous` 是保留字，**不能注册为用户名**（大小写不敏感）；
- 异步完成的动作（`TASK_DEQUEUE`、`BACKFILL_FINISH`、`RECONCILE_DONE`）记 `system`，
  不伪造发起人；发起动作记真实用户，两者共享 `object_id`，可按对象 id 关联还原「谁发起 → 何时完成」；
- `result` 取值为 `SUCCESS` / `FAILED`（登录失败、原密码错误等记 `FAILED`）；
- 被拒的请求（401/403）**不写审计**，避免刷表（见 B42）。

## 1. 基础约定

| 项 | 约定 |
|---|---|
| 基础路径 | `/api/v1`（前端通过 `VITE_API_BASE_URL` 配置，默认 `/api`） |
| 传输 | HTTPS（生产）/ HTTP（本地开发），`Content-Type: application/json; charset=utf-8` |
| 时间 | ISO-8601，UTC（如 `2026-11-24T01:00:00Z`） |
| 追踪 | 请求头 `X-Trace-Id` 可选；响应头与响应体 `traceId` 必有一致值 |
| 认证 | T002 仍未实现登录，**只能监听本机/内网**；鉴权在后续里程碑引入 |
| 同源 | 开发期 Vite 代理、生产期 Nginx 反代，后端不开启 CORS |

## 2. 统一响应包装

```json
{
  "code": "OK",
  "message": "ok",
  "data": {},
  "traceId": "3f1c9a2e-7b0d-4c2a-9f7e-1a2b3c4d5e6f",
  "errors": { "name": "名称不能为空" }
}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `code` | string | 业务码；`OK` 表示成功，其余见 §3 |
| `message` | string | 面向人的简短说明，禁止包含堆栈、SQL、连接串、密码 |
| `data` | object \| null | 业务数据；失败时为 `null` |
| `traceId` | string | 与响应头 `X-Trace-Id` 一致，日志模板 `%X{traceId:-}` 同步输出 |
| `errors` | object? | 仅参数校验失败时出现：字段名 → 可读原因 |

### 2.1 traceId 规则

- 调用方传入符合 `[A-Za-z0-9_-]{8,64}` 的值时原样沿用；
- 其它情况（缺失、过短、含空格/特殊字符、超长）由服务端生成 UUID v4，防止日志注入；
- 前端展示的 traceId 与后端日志可直接对应。

## 3. 错误码（T002 生效）

| code | HTTP | 含义 |
|---|---|---|
| `OK` | 200 | 成功 |
| `VALIDATION_FAILED` | 400 | Bean Validation 失败，`errors` 给出字段原因 |
| `BAD_REQUEST` | 400 | 语义非法（主机格式、端口范围、MySQL 配了 HTTP 端口等） |
| `NOT_FOUND` | 404 | 数据源/接口不存在 |
| `CONFLICT` | 409 | 名称重复等唯一性冲突 |
| `FORBIDDEN` | 403 | 主机不在白名单内 |
| `FEATURE_NOT_FOUND` | 404 | 功能开关 key 不存在（运维中心 → 功能开关，ADR-0066） |
| `ETL_DISABLED` | 403 | 实时 ETL 能力未启用（运行时功能开关 `etl` 关闭；默认值来自 `dataark.etl.enabled=false`） |
| `FLINK_SQL_DISABLED` | 403 | Flink SQL 流式任务未启用（运行时功能开关关闭；默认值来自 `dataark.flink-sql.enabled=false`） |
| `FLINK_SQL_TARGET_CONFLICT` | 409 | Flink SQL 任务保存/更新时，目标 Doris 表已被其它任务占用（消息列出冲突任务） |
| `FLINK_SQL_SERVER_ID_CONFLICT` | 409 | Flink SQL 任务保存/更新时，两侧 server-id 区间与其它任务重叠（消息列出占用任务/区间） |
| `FLINK_SQL_TASK_ACTIVE_RUN` | 409 | Flink SQL 任务已有活跃运行（启动/删除时拒绝） |
| `FLINK_SQL_VALIDATION_FAILED` | 409 | 启动前复验为 `FAILED`，不能启动 |
| `FLINK_SQL_L4_UNAVAILABLE` | 409 | 启动前 L4 离线编译不可用（未验证），不能启动 |
| `FLINK_SQL_UNVERIFIED` | 409 | 启动前元数据/校验输入不可用（未验证），不能启动 |
| `FLINK_SQL_STRUCTURE_CHANGED` | 409 | 启动前发现源/目标表结构指纹与保存版本不一致（结构漂移） |
| `FLINK_SQL_DEDICATED_DISABLED` | 409 | 运行只支持专属集群，但 `dataark.engine.dedicated.enabled=false` |
| `FLINK_SQL_DEDICATED_CAPACITY` | 409 | 启动前复核专属集群数量或内存容量不足（不排队、不创建集群） |
| `FLINK_SQL_ENGINE_NOT_CONFIGURED` | 409 | SQL Client / Flink home / 连接器 jar 配置不完整，无法提交 |
| `FLINK_SQL_SUBMIT_FAILED` | 409 | 专属集群申请或提交前内部异常；运行记录保留 FAILED 并清理资源。SQL Client 提交失败通常以 `201 + run.status=FAILED` 返回 |
| `MASTER_KEY_MISSING` | 500 | 未配置 `DATAARK_MASTER_KEY`，无法保存/读取密码 |
| `SECRET_DECRYPT_FAILED` | 500 | 密文被篡改、AAD 不匹配或密钥版本变化 |
| `METADATA_READ_FAILED` | 502 | 远端读取元数据失败（连接/权限/表不存在于远端），原因已脱敏 |
| `INTERNAL_ERROR` | 500 | 未预期错误，响应只含 traceId，堆栈仅进服务端日志 |

## 4. 已实现接口

### 4.1 `GET /api/v1/health`（T001）

进程存活检查（liveness）。只读进程自身信息，不访问数据库或外部系统。

```json
{
  "code": "OK",
  "message": "ok",
  "data": {
    "status": "UP",
    "application": "dataark-server",
    "version": "0.3.0",
    "commit": "3594e67",
    "buildTime": "2026-12-08T02:30:00Z",
    "profile": "local",
    "javaVersion": "21.0.11",
    "startedAt": "2026-11-24T01:00:00Z",
    "uptimeSeconds": 42
  },
  "traceId": "…"
}
```

`status=UP` 只代表管理进程可用；外部依赖健康在数据源测试与后续里程碑中单独判定。

**构建标识（2026-12-08 起）**：`version` 是交付包标签，`commit` 是 git 提交短 SHA，
`buildTime` 是构建时间（UTC）；三者由打包入口注入（`deploy/onsite/build-bundle.sh` 与三份 Dockerfile），
未注入时为 `unknown`。现场排查「这台机器装的是哪个包」看这三个字段即可，不必翻 MANIFEST 或镜像 label：

```bash
curl -s http://127.0.0.1:8080/api/v1/health | grep -o '"version":"[^"]*"\|"commit":"[^"]*"\|"buildTime":"[^"]*"'
docker inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' dataark/dataark-server:0.3.0
```

`commit` 带 `+dirty` 说明镜像不是从干净工作区构建的 —— 这种包不能当作可复现的发版产物。

### 4.2 数据源管理（T002）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/datasources` | 列表（非敏感视图） |
| POST | `/api/v1/datasources` | 新建（201） |
| GET | `/api/v1/datasources/{id}` | 详情 |
| PUT | `/api/v1/datasources/{id}` | 修改（密码可选） |
| DELETE | `/api/v1/datasources/{id}` | 删除（级联删除密文） |
| POST | `/api/v1/datasources/test` | 用临时信息试连，不落库 |
| POST | `/api/v1/datasources/{id}/test` | 测试已保存数据源并刷新状态 |

**密码语义（重要）**

1. 请求中的 `password` **只写不读**：所有响应（含列表、详情、测试结果）都不包含密码或密文；
2. 修改时 `password` 省略或为空字符串 = 保持原密码，避免“编辑表单未回显密码导致清空凭据”；
3. 保存时使用 AES-256-GCM 加密，AAD 绑定数据源 ID（密文不能在其它记录上解密）；
4. 未配置主密钥时返回 `MASTER_KEY_MISSING`，**不存在明文降级路径**。

**端口与类型规则**

| 类型 | JDBC 端口默认 | HTTP 端口 |
|---|---|---|
| MySQL | 3306 | 不允许配置 |
| Doris | 9030（FE 查询） | 省略默认 8030（FE HTTP / Stream Load 入口） |

**连接测试分级**

```text
MySQL : TCP 连通性 → JDBC 认证 + SELECT 1 → CDC 权限预检 → binlog 配置预检
Doris : TCP 连通性 → JDBC 认证 + SELECT 1 → FE HTTP 端口(/api/health)
```

- TCP/JDBC/HTTP 失败即停止，后续步骤标记 `SKIPPED`，不做“部分成功”的模糊结论；
- 失败原因经脱敏（只暴露异常类型、SQLState、vendor code），不回传原始异常文本；
- 对已保存数据源测试成功后 `status=UP`，失败为 `DOWN`，同时刷新 `lastCheckedAt`；
- 修改连接信息（类型/主机/端口/库/账号）会把状态重置为 `UNKNOWN`，防止旧结论误导。

**`WARN`（2026-12-03 新增）**：两段 CDC 预检（权限 / binlog 配置）不满足时记为 `WARN`，
**不影响 `success`、不把数据源置为 `DOWN`**。理由：连接可用与否、CDC 前置条件是否满足是两个维度，
混成一个布尔值会让页面开始撒谎。CDC 是否可用由 `capabilities.cdc` 单独表达（任一步 `WARN` 即 `FAILED`）。

**CDC 权限预检（MySQL）**

1. `SELECT CURRENT_USER()` 取当前账号（用于生成 GRANT 语句，不落库明文之外的额外信息）；
2. `SHOW GRANTS` 解析授权文本。**注意它不展开角色授权**（角色只显示为 `GRANT 'role'@'%' TO ...`），
   只看文本会把「角色授权」误判成缺权限；
3. 因此再做实测：`SHOW MASTER STATUS`（8.4 用 `SHOW BINARY LOG STATUS`，8.0 自动回落）判
   `REPLICATION CLIENT`，`SHOW BINLOG EVENTS LIMIT 1` 判 `REPLICATION SLAVE`；
4. **冲突时以实测为准**；实测不可用而文本已列出时标注“可能受代理/中间层限制”；
5. **绝不实测 `FLUSH TABLES WITH READ LOCK`**——那会真的锁住生产源库并阻塞写入。
   `RELOAD` 只能依据授权文本判断，并接受动态权限 `FLUSH_TABLES` 等价。

按要求判定：`SELECT`（全局或目标库级）、`SHOW DATABASES`、`REPLICATION CLIENT`、`REPLICATION SLAVE`、
`RELOAD`（仅在快照加锁时；开启「快照不加锁」后不再要求）。**表级/库级 SELECT 仍判为 GRANTED**
（当前默认库可用，不误报为缺失），但范围不足时 notes 会明确提示改用完整授权 SQL。

**完整授权输出（`grantScript` / `grantStatements`，2026-12-31 起）**

- 响应新增 `grantScript`（string，不为 null）：包含账号/用途/安全说明注释与全部可执行 GRANT 的
  **完整全局基线脚本**；`grantStatements` 改为同一基线的**可执行语句列表**（只含 `GRANT ...;`，
  不含注释）。两者由同一生成结果构造、顺序稳定、同输入确定。
- 生成条件：`CURRENT_USER()` 可读，且（任一必需权限判定为 `MISSING`/`UNKNOWN`，或当前账号不具备
  全局 `SELECT ON *.*`）。当前默认库仅表级/库级 SELECT 时即使单项判定 GRANTED 也会生成完整脚本；
  仅有 binlog 阻断而全局基线已满足时不生成 GRANT 脚本；账号不可读时 `grantScript=""`、
  `grantStatements=[]` 并说明原因。
- 脚本固定使用全局 `ON *.*`：`SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT`；
  快照加锁时另含 `RELOAD`，并在注释中给出 `FLUSH_TABLES` 替代说明（默认只授 RELOAD，二选一）；
  快照不加锁时不含 `RELOAD` / `FLUSH_TABLES`。**不再生成默认库范围（如 `ON demo.*`）的 SELECT**。
- 账号取自 `CURRENT_USER()` 并沿用现有反引号/主机转义；不含密码、连接串、`WITH GRANT OPTION`、
  `CREATE USER`，平台不会自动执行 GRANT。脚本可重复执行（幂等）。
- 安全取舍：全局 SELECT 会覆盖该 MySQL 上所有业务库，范围大于按库最小权限；DBA 如只批准指定库，
  应走人工审批并另立最小权限需求，不能把全局脚本称为“最小权限”。
- 前端结果面板以 `grantScript` 单块展示，只保留一个“复制完整 SQL”主操作；复制内容与 `grantScript`
  完全一致（含注释与全部语句），不再按条复制。
- `grantStatements` 的语义变化（缺项增量 → 完整全局基线）是对旧 API 消费方的行为变更；字段类型不变。

示例（快照加锁）：

```sql
-- DataArk CDC 源库账号的完整授权脚本
-- 适用账号：reader@%（来自 CURRENT_USER()）
-- 本脚本覆盖该 MySQL 的所有数据库（全局 SELECT / SHOW DATABASES）；执行后请回到数据源「测试连接」重新检测。
-- 本脚本不处理 binlog 参数（log_bin / binlog_format / binlog_row_image 等）。
-- 可重复执行；不会创建账号、不会授予 GRANT OPTION、不会修改数据。
-- 当前使用默认快照加锁：包含 RELOAD。若 DBA 只愿授予动态权限，可用下一行替代 RELOAD（二选一，不要同时授予）：
-- GRANT FLUSH_TABLES ON *.* TO `reader`@`%`;

GRANT SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO `reader`@`%`;
GRANT RELOAD ON *.* TO `reader`@`%`;
```

> 实测事实（MySQL 8.0.46）：`SHOW GRANTS` 本身的读取不需要额外权限；`SHOW MASTER STATUS` 需要
> `SUPER` 或 `REPLICATION CLIENT`；`SHOW BINLOG EVENTS` 需要 `REPLICATION SLAVE`；
> `FLUSH TABLES WITH READ LOCK` 需要 `RELOAD` **或** 动态权限 `FLUSH_TABLES`。

**binlog 配置预检（MySQL）**

`SHOW VARIABLES` 读取，无额外权限要求（实测受限账号可读）。判定分两级：

| 变量 | 要求 | 级别 | 生效方式 |
|---|---|---|---|
| `log_bin` | `ON` | 阻断 | **改配置文件 + 重启 mysqld** |
| `binlog_format` | `ROW` | 阻断 | `SET GLOBAL` 动态生效（8.4 已移除该变量，读不到视为满足） |
| `binlog_row_image` | `FULL` | 阻断 | 动态生效（`MINIMAL`/`NOBLOB` 会让 CDC 拿不到完整行像） |
| `binlog_row_value_options` | 不含 `PARTIAL_JSON` | 阻断 | 动态生效 |
| `binlog_expire_logs_seconds` | ≥ 1 天 | 建议 | 动态生效（保留期过短，大表快照期间位点可能被清理） |
| `binlog_do_db` / `binlog_ignore_db` | 不过滤目标库 | 阻断 | 配置项 |
| `server_id` | 不检查 | — | CDC 使用自己的 server-id |

读不到变量时判 `UNKNOWN` 并在页面写明“无法判定”，**不默认通过**。
若 `binlog_format` 在源库上根本不存在（某些版本会移除它），判阻断并给出升级/补丁的出路（见下）。

**源库版本与 CDC 可行性（2026-12-04 实测修正）**

平台**不按版本设墙，也不按版本猜**，只看源库实际能力：

| 实际读到的情况 | 结论 |
|---|---|
| `binlog_format=ROW` | 通过（8.0.x、8.4.x 的常态） |
| `binlog_format` 不是 `ROW` | 阻断，给出 `SET GLOBAL binlog_format='ROW'` |
| `binlog_format` **不存在** | 阻断，并给两条出路：升级连接器，或改用仍保留该变量的源库版本 |
| 一个变量都没读到 | `UNKNOWN`，"无法判定"，不默认通过 |

**MySQL 8.4.5 已实测可跑 CDC**（快照 + 增量，官方连接器，无需补丁）；
8.4 早期补丁版未逐个验证，但同属 8.4 系列。此前文档里"8.4 不支持、因为移除了
`SHOW MASTER STATUS` / `binlog_format`"的说法**都是错的**，见 ADR-0056。

**`snapshotLockingMode`（可选，仅 MySQL 源库）**

- `NONE` = 快照不加锁：提交任务时生成 `debezium.snapshot.locking.mode: none`，
  不再需要 `RELOAD`/`FLUSH_TABLES`（现场 DBA 最常见的唯一卡点）；
- 留空/省略 = 默认加锁（需要 `RELOAD` 或 `FLUSH_TABLES`）；
- 只接受 `NONE`，其它值 400；Doris 数据源传该字段 400；
- 切换后请重新点一次「测试连接」：预检结论（`RELOAD` 是否必需、`capabilities.cdc`）不会自动刷新，
  旧结论会一直留在 `lastTestDetail` 里直到下次测试；
- **代价必须说清**：不加锁的初始快照不保证时间点一致。平台默认走增量快照（lock-free），
  因此常规场景影响有限；但这不是“零成本开关”（见 ADR-0055）。

**示例：新建并测试**

```bash
# 1) 新建（密码只在请求体里）
curl -s -X POST http://127.0.0.1:8080/api/v1/datasources \
  -H 'Content-Type: application/json' \
  -d '{"name":"demo-mysql","type":"MYSQL","host":"127.0.0.1","port":3306,
       "database":"demo","username":"reader","password":"***","timeZone":"GMT+08:00"}'

# 2) 用已保存凭据测试
curl -s -X POST http://127.0.0.1:8080/api/v1/datasources/ds_xxx/test \
  -H 'Content-Type: application/json' -d '{}'
```

**`timeZone`（可选，仅 MySQL 有意义）**

- 源库服务器时区，必须与 MySQL 实际偏移一致：Debezium 会强校验，不一致时 CDC 作业
  启动即抛 `ValidationException` 并无限重启（2026-12-03 现场事故，见 ADR-0054）；
- 留空（或空串）= 提交时自动探测（输出 `GMT+08:00` 这类数字偏移）；
- 保存时用 `ZoneId` 校验，`CST` 这类有歧义的缩写返回 400；
- 优先级：数据源配置 > `DATAARK_ENGINE_SOURCE_TIME_ZONE` > 自动探测 > UTC。

**主机校验（SSRF 收敛）**

- 只接受主机名或 IPv4 字面量，禁止协议、端口、路径、账号；
- 拒绝云元数据地址（`169.254.0.0/16`、`metadata.google.internal` 等）；
- 库名限制为 `[A-Za-z0-9_$-]{1,64}`，避免拼进 JDBC URL 时注入参数；
- 可选白名单 `DATAARK_ALLOWED_HOSTS`，配置后只允许清单内主机。

### 4.x 列子集同步（ADR-0045）

`tables[].columns` 非空 = **只同步这些列**（生成 `transform.projection`）；空 = 全列直通。

只同步部分列时**必须**同时传 `partialColumnUpdate: true`，后端会成对输出
`sink.properties.partial_columns: "true"` 与 `sink.properties.columns: "<映射列>"`。
**两者缺一不可**（实测：只给前者，Doris 会把未同步列写成 NULL）；否则：

- 提交时返回 **409**：`Doris 在未开启部分列更新时，会把未同步的列覆盖成默认值/NULL`；
- 即使开启，目标表也必须是 `UNIQUE KEY`（merge-on-write）：非唯一键表同样 409；
- 部分列更新**只支持单表任务**（columns 头是作业级单一值）：多表 + 开关 → 400。

**同表多任务写入重叠**（ADR-0046 / ADR-0047）：

- 存在重叠且**未确认** → 保存返回 **400**，消息列出对方任务、目标表、重叠列与"后到者赢"；
- 传 `sharedTableWriteAcknowledged: true` 确认后保存成功，且 `warnings` **仍随响应返回**
  （确认不等于没问题），确认动作与重叠清单写入审计 `TASK_CREATE`/`TASK_UPDATE` 的 detail；
- 严格模式 `dataark.task.allow-shared-write=false`：无论是否确认都拒绝，等于强制列级互斥；
- 判定规则见 ADR-0046：两边都是全列 → 不报；一方全列、一方部分列 → 报；两边部分列 → 取交集。
  **对存量任务同样强制**：已存在的重叠任务下次保存需确认一次。
- 若目标表已被 Flink SQL 独占声明占用，保存/更新返回 **409 `FLINK_SQL_TARGET_CONFLICT`**，消息指出冲突 Flink SQL 任务；
  共享写确认、部分列确认与严格模式均不能绕过。保存拒绝审计 `TASK_SAVE_REJECT`，启动拒绝审计 `TASK_RUN_REJECT`；
  CDC/ETL 之间仍沿用上述共享写策略，不创建 Flink SQL 声明。

读取表结构失败时该守卫**降级放行并记告警**（元数据故障不应阻断所有提交）。

## 5. 元数据只读接口（T003）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/datasources/{id}/tables` | 默认库的表/视图列表 |
| GET | `/api/v1/datasources/{id}/schema?table=xxx` | 指定表的列、索引或 Doris Key 模型 |
| POST | `/api/v1/datasources/{id}/bounds` | 单列 MIN/MAX 区间（补数/核对「一键填充」，左闭右开建议值） |

**约束**

1. **库名只取数据源配置**，接口不接受 `database` 参数，避免被用于跨库探测；
2. 表名必须是 `[A-Za-z0-9_$]{1,64}`，用于 `SHOW CREATE TABLE` 前会先做白名单校验再反引号包裹；
3. 全部为只读查询（information_schema / SHOW CREATE TABLE），不建表、不改表、不写数据；
4. 列数上限 500，超过时返回 `truncated=true`，避免超宽表把响应撑爆；
5. 远端读取失败返回 **502** + `METADATA_READ_FAILED`，原因经脱敏（异常类型/SQLState），
   不把原始 SQL 或连接信息回传给前端；
6. `estimatedRows` 来自统计信息，可能缺失或过期，**不得当作准确行数**用于核对结论。

**MySQL 与 Doris 的差异**

| 项 | MySQL | Doris |
|---|---|---|
| 列 | `information_schema.columns`（`column_type`/`column_key`） | 同源查询；若无 `column_type`/`column_key` 列自动降级为 `data_type` |
| 索引 | `information_schema.statistics` | 无二级索引，`indexes` 返回空数组 |
| Key 模型 | 无 | 解析 `SHOW CREATE TABLE` 得到 `keyModel`（UNIQUE/DUPLICATE/AGGREGATE + 分桶/副本） |
| 视图 | `type=VIEW` | 同 |

### 5.1 只读查询与数据浏览（ADR-0042）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/datasources/{id}/tables/{table}/rows` | 分页浏览表数据（SQL 由服务端拼） |
| POST | `/api/v1/datasources/{id}/query` | 执行只读 SQL（`SELECT`/`WITH`/`SHOW`/`DESC`/`EXPLAIN`） |

**为什么这不是"任意 SQL 执行器"**（ADR-0006 第 2 条在此收窄为"不得提供任意 SQL（含写）"）：

1. **只读白名单**：首关键字必须是 `SELECT`/`WITH`/`SHOW`/`DESC`/`EXPLAIN`，且只允许单条语句；
   DML/DDL/DCL、事务控制、`CALL`、`LOAD DATA`、`HANDLER`、`LOCK`、`SET` 一律 400；
2. **语句内危险构造拒绝**：`INTO OUTFILE/DUMPFILE`、`FOR UPDATE`、`LOCK IN SHARE MODE`、
   `LOAD_FILE(`、`PROCEDURE ANALYSE`、MySQL 可执行注释 `/*! … */`、`EXPLAIN ANALYZE`；
3. **语句检查在"净化后文本"上做**：先把字符串字面量/引号标识符/注释替换成空白，
   既不会误杀 `WHERE name = 'delete'`，也不会被注释绕过；
4. **连接只读**：`Connection.setReadOnly(true)` + `SET SESSION TRANSACTION READ ONLY`（MySQL）；
5. **库固定取数据源配置**，仍不接受 `database` 参数（不开放跨库探测）；
6. **资源上限**：默认 500 行（上限 5000）、10 秒（上限 60 秒）、单元格 1000 字符、结果 8 MB、
   全局并发 4（满了返回 **429** + `QUERY_BUSY`）；
7. **审计**：每次查询写 `DATASOURCE_QUERY`（数据源、表、行数、耗时、截断、SQL 摘要 + 指纹）。

**单元格取值**（前端不要二次转换）：`null` = SQL NULL（与空串 `''` 区分）；
字符串 = 文本 / 超出 2^53-1 的 `BIGINT` / `DECIMAL` / 日期时间 / 二进制十六进制预览；
数字 = 安全范围内的整数或浮点。

**分页浏览的排序**：`orderBy` 必须是该表真实存在的列；缺省用主键（MySQL `PRI`、Doris UNIQUE 表的 `UNI`）；
两者都没有时按存储引擎顺序返回，并在 `warnings` 里提示"翻页顺序可能不稳定"。

**仍不提供**：导出 CSV、写操作、跨库浏览、列级脱敏（见 ADR-0042 §7）。

**Doris Key 模型必须显式展示**：UNIQUE 表在没有 Sequence Column 时可能因乱序写入用旧值覆盖新值，
属于补数与切换前的关键风险项，界面上以高亮卡片 + 风险提示呈现。

**示例**

```bash
curl -s http://127.0.0.1:8080/api/v1/datasources/ds_xxx/tables
curl -s "http://127.0.0.1:8080/api/v1/datasources/ds_xxx/schema?table=orders"
```

Doris 表结构响应片段：

```json
{
  "code": "OK",
  "data": {
    "database": "analysis",
    "table": "tbl_detailmasterlog",
    "engine": "OLAP",
    "columns": [{ "name": "STRCALLSERIALNO", "dataType": "varchar(64)", "nullable": false, "columnKey": "", "position": 1 }],
    "indexes": [],
    "keyModel": {
      "type": "UNIQUE",
      "keyColumns": ["STRCALLSERIALNO", "DTCALLSTARTTIME"],
      "distributionColumns": ["STRCALLSERIALNO"],
      "buckets": 10,
      "replicationNum": 1
    },
    "truncated": false
  }
}
```

## 5.5 实时 ETL 校验与试算（P2）

> 受运行时功能开关 `etl` 控制（默认值来自 `dataark.etl.enabled`，默认关闭；管理员可在
> 运维中心 → 功能开关修改）；关闭时接口返回 `403 ETL_DISABLED`
> （语义是"本环境未启用该能力"，不是参数错误）。生产环境在 G 门禁通过前必须保持关闭。

### 5.5.1 能力清单

`GET /api/v1/etl/capabilities`

返回函数白名单（`ROUND` / `UPPER`，含参数类型）、可用类型、限制、**禁止项**与
`sql`（SQL 模式是否可用、支持的语法子集与同一份禁止项）。
这是能力的**唯一真源**，前端不得重复维护一套规则——两边一旦漂移，用户会看到"界面允许但后端拒绝"。

### 5.5.2 校验与样本试算

`POST /api/v1/etl/validate`（**不落库**，只做校验与预览）

请求要点：

| 字段 | 说明 |
|---|---|
| `sourceTable` / `sinkTable` | `db.table` |
| `computedColumns[].expression` | **AST JSON**（唯一真实来源） |
| `filter.expression` | AST JSON；**仅可引用源表字段**（引用计算列返回 `E310`，属产品边界） |
| `sampleTrial` | `true` 时执行真实样本试算（只读、限行、有审计） |
| `inputMode` | `BUILDER`（默认）/ `SQL`；旧请求不传等同 `BUILDER` |
| `sqlText` | SQL 模式原文（上限 8000 字符）；服务端重新解析，不信任请求里的派生字段 |

响应 `data.status` 是**四态**，不可折叠：

| 状态 | 含义 | 界面要求 |
|---|---|---|
| `PASSED` | 静态 + L4 编译校验都通过 | 显示"校验通过" |
| `FAILED` | 有静态问题或 L4 编译失败 | 显示问题码、字段与建议 |
| `L4_UNAVAILABLE` | 缺少 CDC 依赖，**没有**被真实引擎验证 | 显示"未验证"，**不得**显示通过 |
| `UNVERIFIED` | 未执行编译校验 | 显示"未验证" |

`problems[]` 每项含 `code`（稳定问题码）、`field`（出错的计算列/`filter`/目标列）、
`position`（SQL 模式可得时的 1-based 位置，可为空）、`message`、`suggestion`（可执行修正建议）。

样本试算（`trial`）只回显**被引用的源列**与计算结果，并逐行标注 `filterPassed`；
`truncated=true` 表示被行数上限截断（必须如实展示）。

SQL 模式（批次 S）下：

- 请求带 `inputMode=SQL` 与 `sqlText`；服务端按当前路由源表列与目标写入列重新编译为
  `cols mappings + computedColumns AST + filter AST`，不采信客户端同时提交的派生字段；
- 校验响应 `columns[]` 返回**全部输出列**（基础映射 + 计算列），`sql.normalizedSql` 为规范化 SQL，
  `sql.outputs[]` 含每列的 `sourceColumn/computed/cdcText/mysqlText/type/nullable`；
- 试算继续由平台从已校验 AST 渲染只读 SQL，不执行用户原文；`trial.computedColumns` 包含全部输出列；
- SQL 专属问题码为 `E400–E406`（`E340/E310` 复用既有语义）；具体白名单/类型规则仍以能力清单为准；
- 保存任务时服务端同样重新解析 SQL 并生成不可变版本；修改 SQL 生成新版本，旧版本不变。

### 5.5.3 编辑方式转换（T07）

`POST /api/v1/etl/convert`（**只读、不落库、不提交作业**；受运行时功能开关 `etl` 控制，关闭时 403）

把单表路由在 `BUILDER` / `SQL` 两种输入方式之间转换，仅生成编辑候选：

| 方向 | 做法 | 阻断条件 |
|---|---|---|
| 构建器 → SQL | 列映射在前、计算列在后，过滤 AST 渲染为 `WHERE`（复用 `CdcRenderer`，不另写渲染规则），再用 SQL 编译门面重新编译校验 | SQL 无法表达或重新编译失败（如目标列覆盖不全、目标列不存在/容量不足、表达式不合法） |
| SQL → 构建器 | 复用 SQL 编译门面的派生结果（列映射 + 计算列 AST + 过滤 AST），清掉 SQL 原文 | SQL 编译存在问题时禁止切换 |

请求字段：`sourceDatasourceId`、`sinkDatasourceId`、`sourceTable`、`sinkTable`、`targetMode`、
`columns`（当前列映射）、`etl`（当前模式配置）。
响应 `data`：

- `route`：转换候选（目标模式配置；`targetMode=BUILDER` 时 `etl.sqlText` 为空）；
- `normalizedSql`：规范 SQL（构建器目标时仅作参考，不写回路由）；
- `problems`：阻止转换的问题（稳定问题码、字段、原因与建议；转换目标非法时为 `E407`）。

**强约束**：`problems` 非空时前端不得应用 `route`，必须保留原配置并展示问题；
用户确认前切换不会改本地配置。转换不替代保存前校验，保存仍走既有 SQL 重编译、L4、治理与版本流程。
构建器 → SQL 仅生成候选，不保证保存通过；SQL 模式仍要求目标写入列全覆盖。

**不会提交 Flink 作业**：静态与 L4 都在服务端离线完成，因此前端频繁校验不会在集群堆作业。

---

## 5.6 Flink SQL 流式任务（路线 3 / R3-T01–R3-T05）

独立任务类型与命名空间（`/api/v1/flink-sql/**`），不改现有 CDC 任务、批次 S/ETL 的接口与模型。
首期规格见 [ETL-FLINK-SQL-STREAMING-SPEC](ETL-FLINK-SQL-STREAMING-SPEC.md)（Issue #11）。

**开关**：默认值来自 `dataark.flink-sql.enabled=false`；自 ADR-0066 起管理员可在
**运维中心 → 功能开关**（`PUT /api/v1/features/flink-sql`）运行时开启/关闭，立即生效、无需重启。
关闭时前端入口隐藏，下列接口返回 `403 FLINK_SQL_DISABLED`（语义是“本环境未启用该能力”，
不是参数错误）；已运行作业不会被开关自动终止。与 `dataark.etl.enabled` 独立。

当前切片（R3-T01–R3-T05）提供能力/校验、独立任务/不可变版本、最小运行闭环、运行可靠性与治理，
以及受限投影表达式、可选 WHERE 与 BIGINT：

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/flink-sql/capabilities` | 能力清单：类型/函数/运算符/投影形态/禁止项/限制/引擎版本 |
| POST | `/api/v1/flink-sql/validate` | 草稿校验：只读元数据 → 静态校验 → L4 离线编译 → 四态结论/问题/脱敏 SQL 预览 |
| POST | `/api/v1/flink-sql/tasks` | 创建独立 Flink SQL 任务与不可变版本 1；必须校验 `PASSED` |
| GET | `/api/v1/flink-sql/tasks` | 任务列表（含当前版本快照） |
| GET | `/api/v1/flink-sql/tasks/{id}` | 任务详情（当前版本） |
| PUT | `/api/v1/flink-sql/tasks/{id}` | 更新任务：服务端重验，追加新版本，历史版本只读 |
| DELETE | `/api/v1/flink-sql/tasks/{id}` | 删除任务（存在活跃运行时拒绝；级联版本与运行记录） |
| GET | `/api/v1/flink-sql/tasks/{id}/versions` | 不可变版本列表（倒序） |
| GET | `/api/v1/flink-sql/tasks/{id}/versions/{version}` | 指定版本快照 |
| POST | `/api/v1/flink-sql/tasks/{id}/validate` | 以已保存当前版本复验；结构漂移追加 `F180` 并返回 `FAILED` |
| POST | `/api/v1/flink-sql/tasks/{id}/runs` | 启动一次运行（重验 → 专属集群 → SQL Client 提交）；可能返回 `FAILED` 运行记录 |
| GET | `/api/v1/flink-sql/tasks/{id}/runs` | 运行列表（只读；状态由后台巡检推进） |
| GET | `/api/v1/flink-sql/runs/{runId}` | 运行详情（只读；状态由后台巡检推进） |
| POST | `/api/v1/flink-sql/runs/{runId}/stop` | 停止=取消（不生成保存点；进入 STOPPING，终态后由巡检回收集群）；终态重复调用幂等 |

### 5.6.1 能力清单

`GET /api/v1/flink-sql/capabilities` 返回服务端唯一真源（前端只展示/守卫，后端强制校验）：

| 字段 | 说明 |
|---|---|
| `phase` | 当前阶段，R3-T05 为 `R3-T05` |
| `types` | 当前已开放类型：`INT`、`BIGINT`、`DECIMAL(p,s)`、`VARCHAR(n)`；Doris 元数据的 `decimalv3(p, s)` / `decimalv2(p, s)` 归一为 Flink `DECIMAL(p,s)`，不把存储引擎别名带进生成 SQL |
| `functions` | 当前为空；函数逐项经 L4 + 真机证据后开放 |
| `operators` | 当前开放受限表达式的算术 `+ - * /`、比较 `= <> != < <= > >=`、逻辑 `AND OR NOT`、`IS NULL` / `IS NOT NULL`、`CASE WHEN`、`CAST` |
| `projections` | 当前为裸列、列别名、数值/字符串/NULL 字面量、括号、算术/比较/逻辑、`CASE WHEN`、`CAST`、`IS [NOT] NULL` |
| `forbidden` | 当前拒绝的 JOIN/子查询/聚合/窗口/*/函数/注释/多语句等 |
| `limits` | SQL ≤ 8000 字符、恰好两表、并行度固定 1 等 |
| `engine` | Flink / Flink CDC / Doris connector 版本 |
| `expressionsSupported` / `whereSupported` | R3-T05 均为 `true`；前端按这两个布尔值展示能力边界，不硬编码阶段文案 |

### 5.6.2 草稿校验

`POST /api/v1/flink-sql/validate`，请求字段：

| 字段 | 必填 | 说明 |
|---|---|---|
| `sourceDatasourceId` | 是 | 源 MySQL 数据源（两张源表必须同源） |
| `leftTable` | 是 | FROM 表（左表，决定目标键） |
| `rightTable` | 是 | INNER JOIN 表（右表，必须唯一） |
| `sinkDatasourceId` | 是 | 目标 Doris 数据源 |
| `sinkTable` | 是 | 人工预建的 Doris UNIQUE KEY 表 |
| `sqlText` | 否 | 受控 SELECT 原文；空/超长/非法由校验返回结构化问题（不是 400） |

响应 `data`：

- `status`：`PASSED` / `FAILED` / `L4_UNAVAILABLE` / `UNVERIFIED`，**四态不可折叠**；
- `stages`：`static` 与 `l4` 各自 `executed/passed/detail`；
- `problems`：`code`（稳定问题码，`F1xx`）、`field`、`message`、`suggestion`、`position`（可空）；
- `capabilities`：与能力清单同结构；
- `previewSql`：仅静态校验通过时返回的**完整脱敏执行计划**（运行时 SET + DDL/INSERT + 集群保留数说明；口令固定 `******`）；校验与启动前按当前引擎设置生成，版本里的预览是保存时快照；
- `l4`：`available` / `compiled` / `detail`。

**静态校验范围（R3-T05）**：单条 SELECT、恰好两张同源 MySQL 表、`FROM` 必须为左表、`INNER JOIN` 必须为右表；
每表必须起别名、列必须别名限定；ON 只支持两表列之间的 `=` 与 `AND`；右表 ON 列集合必须包含右表主键/唯一键；
投影支持直通列/列别名或首期受控表达式（列、数值/字符串/NULL/BOOLEAN 字面量、括号、算术 `+ - * /`、比较
`= <> != < <= > >=`、逻辑 `AND OR NOT`、`IS [NOT] NULL`、搜索式 `CASE WHEN ... THEN ... ELSE ... END`、
`CAST(expr AS <type>)`）；非裸列必须显式 `AS`，不支持 `*`；输出列按名称必须覆盖目标表全部列（顺序可不同）。
可选 WHERE 作用于 JOIN 之后的结果集，只能引用两张源表别名列；WHERE、`CASE WHEN`、`AND/OR/NOT` 要求布尔表达式。
函数白名单当前为空，所有函数调用（含聚合/窗口/UDF）在解析阶段拒绝；`IN`、`LIKE`、子查询等未受控表达式同样拒绝。
表达式按保守静态规则推断类型；显式 `CAST` 可收窄到四种列类型，未显式转换的不兼容/收窄写入被拒绝；DECIMAL 运算超过 38 位预精度的结果拒绝。
目标 Doris 表必须是已存在的 UNIQUE KEY 表，目标 Unique Key 仍必须由左表主键直通映射（不允许表达式变换键列）；
源/目标列类型只支持能力清单中的 `INT / BIGINT / DECIMAL(p,s) / VARCHAR(n)`（且必须类型兼容）。

**拒绝示例**：函数调用返回 `F115`；`CAST` 目标类型不在能力清单返回 `F116`；字面量越界返回 `F117`；
DECIMAL 运算/CASE 公共类型超过 38 位返回 `F118`；WHERE/CASE WHEN/AND/OR/NOT 非布尔返回 `F119`；
非裸列投影缺少 `AS` 返回 `F127`；`IN`、`LIKE`、子查询等未受控表达式返回 `F113`；
`LEFT/RIGHT/FULL/CROSS JOIN` 返回 `F130`；右表连接键不唯一返回 `F132`；目标键不来自左表主键返回 `F134`；
投影缺列/多列返回 `F140 / F141`；未声明类型返回 `F150 / F151 / F153`。

**L4 离线编译**：服务端用锁定版本 Flink 1.20.1 + Flink CDC 3.7.0-1.20 连接器 classpath，在进程级复用的独立类加载器中
注册两张 `mysql-cdc` 源表与 Doris sink 的逻辑表 DDL，再用 `explainSql(INSERT)` 生成执行计划；**不提交作业、不连接源/目标库**。
`L4_UNAVAILABLE` 表示依赖不可用（显示“未验证”），不得保存/启动。L4 与预览/提交共享同一语义计划，
`sink.enable-delete` 恒为 `true`；Doris connector 在 delete=true 时规划阶段会访问 FE，因此 L4 仅把目标表绑定
`table.identifier` 替换为空占位值，其余 DDL/INSERT 语义不变。预览与提交仍使用真实目标表；`sink.enable-2pc=false`。

**凭据与审计**：校验只读取元数据（服务端内部只读解密），请求/响应/预览/审计不含口令；预览口令固定掩码。
校验动作写审计 `FLINK_SQL_VALIDATE`（操作者、两张源表与目标表、结论与问题码；不记录 SQL 原文）。

### 5.6.3 任务与不可变版本（R3-T02）

独立持久化模型为 `flink_sql_task` / `flink_sql_task_version`（迁移 `V038`；不改 `sync_task*` 与既有版本/运行表），
版本表只允许 INSERT/SELECT，数据库 BEFORE UPDATE 触发器拒绝修改。任务列表/详情/版本接口返回完整版本快照，
但**永远不返回凭据**。

**保存/更新请求**（`FlinkSqlSaveTaskRequest`）只接受用户可编辑输入：
`name`（必填、全局唯一）、`description`、`sourceDatasourceId`、`leftTable`、`rightTable`、
`sinkDatasourceId`、`sinkTable`、`sqlText`。客户端不能提交查询模型、校验结论、预览、指纹或 server-id；
服务端在每次创建/更新时重新读取元数据、重新解析/静态校验/L4 并派生快照：

- 仅 `PASSED` 才保存；`FAILED` / `L4_UNAVAILABLE` / `UNVERIFIED` 返回 400，且不落任务/版本行；
- 版本快照 `spec` 含：用户 SQL 原文、规范化查询模型（左右表/别名/连接条件/投影）、脱敏 SQL 预览（保存时快照，含运行时 SET 与集群保留数说明）、
  源/目标库表、规则版本、真实 server-id 区间、`sink.label-prefix`、左/右/目标三张表的结构指纹（SHA-256）；
- 版本 `checksum` 为 `spec_json` 的 SHA-256；`PUT` 每次追加下一版本并更新当前版本指针，历史版本不可变；
- 目标表独占（R3-R04/V042）：持久化声明表 `flink_sql_target_claim` 以 `(目标数据源, 规范化库.表)` 为主键，
  任何时刻只有一个 owner；只有 Flink SQL 创建声明，声明由任务当前版本或任一活跃运行绑定的旧版本持有。
  Flink SQL 保存/更新先确认声明再落任务/版本，并发由唯一约束兜底；冲突返回 `409 FLINK_SQL_TARGET_CONFLICT`，
  消息列出冲突任务/版本。检查范围包含其它 Flink SQL 任务当前版本与活跃旧版本、CDC/ETL/SQL 当前版本与活跃旧版本；
  同一任务更新时排除自身。终态/删除时重算释放；历史多写入者迁移写 `task_id IS NULL` 的冲突占位，不自动选赢家。
- 跨通道（R3-R05）：CDC/ETL 保存或启动写 Flink SQL 声明目标时返回 `409 FLINK_SQL_TARGET_CONFLICT` 并指出冲突任务；
  共享写确认、部分列确认与严格模式不能绕过该独占声明；CDC/ETL 之间仍保持共享写确认/部分列/严格模式，不创建声明。
- server-id：每个任务分配左右两个互不重叠的区间（当前分配空间 `15400–24399`，CDC 自动分配空间之后），
  按数值区间而非字符串比较，检查与 CDC/ETL/SQL 任务及其它 Flink SQL 任务的重叠；
  保存/更新前复核，冲突返回 `409 FLINK_SQL_SERVER_ID_CONFLICT`；
- 结构漂移：`POST /tasks/{id}/validate` 使用已保存版本参数重新校验并比对保存时指纹；
  左右表或目标表指纹不一致时追加问题码 `F180`，状态置为 `FAILED`，不改写历史版本。

**审计**：创建/更新/删除分别写 `FLINK_SQL_TASK_CREATE` / `FLINK_SQL_TASK_UPDATE` / `FLINK_SQL_TASK_DELETE`，
对象类型 `flink_sql_task`；已保存版本复验写 `FLINK_SQL_VALIDATE`，对象类型 `flink_sql_task` 并带任务/版本。
保存阶段目标冲突写 `FLINK_SQL_TASK_REJECT`，启动前拒绝写 `FLINK_SQL_RUN_REJECT`；
审计明细只记录名称、版本、目标表/结论/问题码/冲突任务等，不写 SQL 原文与凭据。

**删除护栏**：`FlinkSqlRunGuard` 查询独立的 `flink_sql_run` 活跃态（`SUBMITTING/RUNNING/STOPPING`）；
存在活跃运行时删除返回 `409 FLINK_SQL_TASK_ACTIVE_RUN`。R3-T02 交付时尚无运行表，R3-T03 接入后任务服务未改接口。

**前端**：`/tasks` 的 Flink SQL 页签内提供任务列表、新建、编辑、详情、版本历史与“重开历史版本重新编辑”；
保存按钮仅在当前表单校验 `PASSED` 时可用；编辑/重开回填不会被表单 watcher 误清空；
复验或保存冲突的错误原因直接展示（含冲突任务名）。功能关闭时页签与入口隐藏。

**T02 交付时边界**（已由 R3-T03 运行接口扩展，见 §5.6.4）：当时只保存与复验，不启动/不提交作业。
`POST /api/v1/flink-sql/validate` 草稿的 `previewSql` 使用占位 server-id/label-prefix 与占位作业名，并展示当前引擎设置；
保存版本的 `spec.previewSql` 是保存时快照，使用该版本分配的真实 server-id/label-prefix（口令仍固定 `******`），不能冒充当前执行计划；
校验/启动前重新生成的预览才是权威来源。目标 Doris 表始终由人工预建，
平台不会自动创建或修改目标表结构。

### 5.6.4 运行与生命周期（R3-T03–R3-T04）

独立持久化 `flink_sql_run`（迁移 `V039`）绑定任务与不可变版本；状态沿用
`SUBMITTING/RUNNING/STOPPING/STOPPED/CANCELED/FAILED/FINISHED`，**不使用 `QUEUED`**。
同一任务同时最多一个活跃运行，由部分唯一索引兜底；已有活跃运行时启动返回 `409 FLINK_SQL_TASK_ACTIVE_RUN`，
不排队、不占共享集群。
运行状态由后台巡检按现有状态巡检开关/间隔推进；列表、详情与停止接口不再触发状态刷新，停止只取消并记录
`STOPPING`，终态后由巡检释放专属集群。停止超时从运行自身 `stop_requested_at` 起算。

**启动（`POST /tasks/{id}/runs`）**：

1. 只读取当前保存版本；先用 `FlinkSqlTaskService.prepareStart` 重新读取元数据、重新解析/静态校验/L4，
   比对源/目标结构指纹，并复核目标表独占（含 CDC/ETL 当前版本与活跃旧版本）与 server-id 唯一性。未通过分别返回
   `FLINK_SQL_VALIDATION_FAILED` / `FLINK_SQL_L4_UNAVAILABLE` / `FLINK_SQL_UNVERIFIED` /
   `FLINK_SQL_STRUCTURE_CHANGED` / `FLINK_SQL_TARGET_CONFLICT` / `FLINK_SQL_SERVER_ID_CONFLICT`（均 409），
   且不创建运行、不申请集群。
2. 专属集群未启用返回 `409 FLINK_SQL_DEDICATED_DISABLED`；运行器配置缺失返回
   `409 FLINK_SQL_ENGINE_NOT_CONFIGURED`。启动前还会复核专属集群容量（数量与内存上限），
   不足返回 `409 FLINK_SQL_DEDICATED_CAPACITY`，且不创建运行、不申请集群、不提交；首期不排队。
3. 创建 `SUBMITTING` 运行记录，按运行申请专属 Flink 集群（并行度固定 1，不排队；checkpoint 保留数写入该集群 `flink-conf`）。容量/集群申请失败时
   运行记录收敛为 `FAILED` 并返回 409，不会出现假 `RUNNING`；若与其它启动并发导致申请时容量已满，
   仍返回稳定错误码 `FLINK_SQL_DEDICATED_CAPACITY`，并回收可能已创建的实例。
4. 仅在提交路径解密源/目标数据源口令；按保存版本与本次运行构造执行计划：
   两条 `mysql-cdc` DDL（保存版本的 server-id）→ Doris UNIQUE KEY sink（`sink.enable-delete=true`）→ INSERT；
   作业名/并行度/checkpoint 间隔与模式由计划的运行时 SET 生成。
   Doris label-prefix 增加运行级后缀，避免跨运行冲突。
5. 运行器为本套专属集群准备独立 `lib`（Flink home/lib 全部 jar + CDC 的 mysql/doris pipeline connector
   与 mysql-connector-j，符号链接不可用时复制），通过 `FLINK_LIB_DIR` 使用，不改共享 Flink lib。
6. SQL Client 提交时写仅属主可读写的临时 SQL 文件（POSIX 0600，不支持时退化并记录），使用该运行专属集群的
   `FLINK_CONF_DIR`（`execution.target=remote`、REST/RPC 端口；不再重复设置作业名或并行度）与锁定版本
   `sql-client.sh embedded -f`；从输出或该集群 REST 按作业名取 Job ID；提交后无论成功失败都删除临时目录。
7. 提交成功后记录 `jobId`、`startedAt`、平台状态 `RUNNING` 与 `flink_state` 初始值，写审计
   `FLINK_SQL_RUN_START`。提交失败则记录 `FAILED`、脱敏原因，回收集群并写失败审计；接口仍返回 201 +
   该 `FAILED` 记录（不把失败伪装成成功）。

**作业名**可追踪到任务/版本/运行：`dataark-flink-sql-<taskId>-v<version>-<runId>`；SQL 内
`SET 'pipeline.name'` 与专属集群作业名一致。**checkpoint**：作业名/并行度/间隔/模式由执行计划的运行时 SET 生成；
保留数在 Flink 1.20.1 是集群级配置，由执行计划交给专属集群 `flink-conf` 的
`execution.checkpointing.num-retained`（实测 SQL SET 与 SQL Client `flink-conf` 均不生效；保留 3 时真实作业保留 3 个 checkpoint）。
目录由专属集群 `flink-conf` 的 `state.checkpoints.dir` 继承，重启策略沿用专属集群配置。启动时不覆盖为共享集群。

**TM 看护与自动恢复（R3-T04）**：平台定时巡检所有 `RUNNING` 专属集群实例（默认每 10 秒，
`dataark.engine.dedicated.supervisor-interval-seconds` 可调）；当台账中的 `tmPid` 进程已不存在时，
用该实例原有 `conf`/`lib`/checkpoint 目录仅重启 TaskManager，等待其注册并更新 `tmPid`。
重启与实例释放共用生命周期锁，已释放集群不会被重新拉起；重启失败记录可读 `lastError`，下一轮继续重试。
JobManager 与 checkpoint 目录保持不变，Flink 的 `restart-strategy` 负责让作业从最近 checkpoint 恢复。
平台仍保持 `RUNNING` 与 `flinkState=RESTARTING`，不把 Flink 重启中误报为终态失败。
若 JobManager 进程也已不存活则跳过 TM 重启并记录警告，避免空等超时与资源泄漏。

**状态刷新**：列表/详情会刷新活跃运行，使用其专属集群同一 REST/RPC 端点；映射口径为
`FINISHED→(STOPPING?STOPPED:FINISHED)`、`CANCELED→CANCELED`、`FAILED→FAILED`、`CANCELLING→STOPPING`、
`CREATED/INITIALIZING/RESTARTING/RUNNING/RECONCILING→(STOPPING?STOPPING:RUNNING)`。
RESTARTING/FAILED 的根因取 Flink 异常接口最内层 `Caused by` 并脱敏，运行消息展示；页面在平台状态旁
显示“Flink 重启中”标识；作业在 Flink 中 404 时收敛为 FAILED（STOPPING 时收敛为 CANCELED）并回收。
终态更新 `endedAt` 并释放专属集群；STOPPING 超过 10 分钟未收敛判 FAILED 并回收。

**停止（`POST /runs/{runId}/stop`）**：等于取消，**不生成保存点、不提供恢复**；调用同一专属集群的
Flink cancel。运行尚无 jobId 时返回 409；终态重复调用返回当前记录（幂等）。取消后状态
`STOPPING`→`CANCELED/STOPPED` 并释放专属集群，写 `FLINK_SQL_RUN_STOP`。已处于 `STOPPING` 时再次停止
只刷新/推动收敛，不会重复向 Flink 发送 cancel。取消时作业已不存在则直接收敛 `CANCELED`。
无 jobId、缺少专属集群端点等不可停止状态写拒绝审计（不含凭据）。

**审计（R3-T04 补齐）**：启动受理/提交成功写 `FLINK_SQL_RUN_START`；启动前拒绝（活跃运行、
专属集群禁用、引擎未配置、校验/L4/结构漂移/目标表或 server-id 冲突、容量不足）写
`FLINK_SQL_RUN_REJECT`（对象类型 `flink_sql_task`）；停止请求及取消失败写 `FLINK_SQL_RUN_STOP`；
运行失败、jobGone、停止超时写 `FLINK_SQL_RUN_FAILED`；无 jobId 停止拒绝写
`FLINK_SQL_RUN_REJECT`（对象类型 `flink_sql_run`）。原因文本统一脱敏并截断，不含口令或 SQL 原文。

**凭据边界**：真实口令只存在于提交路径的内存与 0600 临时 SQL；版本、运行记录、API、UI、审计、日志、
运行消息、异常文本均不出现口令或 SQL 原文。运行视图只含脱敏摘要、jobId、jobName、时间、专属集群实例 ID、
基本失败原因，不返回专属集群 REST/RPC 端点。运行/集群申请失败消息经统一脱敏（已知口令、SQL password
字面量、JSON password 字段与 password=... 片段）并截断。

**前端**：任务列表“运行”打开独立运行弹窗，提供运行列表、详情（jobId/作业名/版本/时间/集群/失败原因）、
启动/停止与活跃运行自动刷新；当 `flinkState=RESTARTING` 时在平台状态旁显示“Flink 重启中”并展示
脱敏的最内层根因；不提供补流、核对、编排、保存点、切换双跑等 CDC 专属入口。功能关闭时入口隐藏。

**真机 E2E**：[tests/e2e-flink-sql/run.sh](../tests/e2e-flink-sql/run.sh) 支持 `E2E_SCENARIO=t03|t05`（默认 `t03`）。
`verify.py` 在隔离平台实例
（独立卷/管理员/主密钥、显式 Flink SQL 与专属集群）上验证真实 MySQL→Flink SQL→Doris 的快照、
增量 INSERT/UPDATE/DELETE、维表更新/删除、JOIN 键变化、checkpoint 实际落盘、临时 SQL 清理、审计脱敏、
活跃运行重复启动 409、终态停止幂等、停止后运行终态与专属集群 `DESTROYED`/无残留 Flink JVM；
并 `kill -9` 专属 TaskManager 进程，验证平台保持 `RUNNING`、保留 Flink `RESTARTING`、自动拉起新 TM、
从 checkpoint 恢复为 `RUNNING` 且恢复后继续追平新增数据。`E2E_SCENARIO=t05` 使用独立库
`t05_flink_sql` 与 `verify-t05.py`，在同样隔离环境中验证 CAST/CASE 表达式结果、BIGINT 写入、
WHERE 对 INSERT/UPDATE 的跨边界过滤（被过滤行不出现、UPDATE 变 FALSE 后目标行删除）、维表更新/删除、
JOIN key 变化、TM 丢失后的 checkpoint 恢复与继续追平；T05 证据见
[T05 真机证据](evidence/T05-flink-sql-expressions-2026-12-29.md)。两个场景都不证明复合/多列键、并行度 > 1、
长稳/吞吐或 exactly-once。

---

## 6. 同步任务接口（T005）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/tasks` | 任务列表 |
| POST | `/api/v1/tasks` | 新建任务（产生 v1） |
| POST | `/api/v1/tasks/validate` | **草稿**试校验：不落库，返回问题与脱敏 YAML |
| POST | `/api/v1/tasks/schema-check` | 建任务前结构体检：源表 vs 目标表（缺列/窄列/非 UNIQUE KEY/Key 列不一致/无主键） |
| GET | `/api/v1/tasks/{id}` | 任务详情 |
| PUT | `/api/v1/tasks/{id}` | 修改任务：**追加新版本**，历史版本只读 |
| DELETE | `/api/v1/tasks/{id}` | 删除任务（级联删除历史版本） |
| GET | `/api/v1/tasks/{id}/versions` | 版本列表（倒序） |
| GET | `/api/v1/tasks/{id}/versions/{version}` | 单个版本（含脱敏 YAML） |
| POST | `/api/v1/tasks/{id}/validate` | 重新校验已保存任务的当前版本 |

> ETL 运行时开关关闭时，`POST/PUT /api/v1/tasks` 带 ETL 配置会被 `403 ETL_DISABLED` 拒绝；
> `PUT /api/v1/tasks/{id}` 若当前版本 `etlEnabled=true`，即使请求体刻意去掉 ETL 也会被拒绝且不增长版本，
> 避免静默生成“去 ETL”的新版本。非 ETL 任务编辑不受影响；已保存 ETL 任务的读取、停止/取消、删除
> 仍按既有生命周期规则可用；该开关不是阻断提交/恢复/补数/核对的运行期 kill switch。

### 6.1 版本语义（不可变）

- 每次 `PUT` 都会写入一条新的 `sync_task_version`，`current_version` 递增；
- 历史版本**永不更新**：应用层没有 update 路径，数据库层另有 `BEFORE UPDATE` 触发器兜底
  （直接 `UPDATE sync_task_version` 会报 `sync_task_version 不可修改（版本必须不可变）`）；
- 每个版本保存 `spec_json`（不含任何凭据）+ `checksum`（SHA-256），便于审计与重复判断；
- 删除任务会级联删除其版本，但**不会**改动任何已提交到 Flink 的运行实例（T006 处理）。

### 6.1.1 server-id（B06）

- `sync_task.server_id` 是**任务级权威值**，全库唯一（数据库唯一索引）；
- 创建时留空 → 自动分配（从名字派生值开始探测空位）；更新时留空 → **保持原值**；
- 显式给值会被校验格式与占用，冲突时返回 400 并指出占用任务；
- 版本快照里也存 serverId（历史留痕），但提交时以任务行为准；
- `GET /api/v1/tasks/server-ids` 返回已占用清单（界面提示/排障）。

### 6.1.2 sequence 列（B05）

- `sequenceColumn`（可选，目标列名）→ pipeline 输出
  `sink.table-create-properties.function_column.sequence_col`；
- 配置后 Doris 按该列比较新旧版本，**迟到的旧值不会覆盖新值**；
- **不配置 = 按到达顺序覆盖**：真实 Doris 实测迟到的旧值会覆盖新值，且不报错；
- 该列必须出现在字段映射的目标列里，否则保存被拒绝（保护会静默失效）。

### 6.2 校验规则（一次返回全部问题）

1. 源数据源必须为 `MYSQL`、目标必须为 `DORIS`，且两者都已配置库名与密码；
2. 表必须写成 `db.table`，且库必须等于所选数据源的库；
3. 字段映射：源列/目标列均为标识符，源列与目标列各自不可重复；
4. 复用引擎 `TaskSpecValidator`：并行度、server-id、fenode、route 覆盖等；
5. 校验通过才生成 YAML 预览；预览中的密码恒为 `******`。

### 6.3 字段映射与 transform

字段映射（`columns`）为空表示全列直通；存在**列改名**时，引擎在 pipeline YAML 中生成：

```yaml
transform:
  - source-table: "demo.orders"
    projection: "id, order_no AS order_code, amount"
```

未改名的列不会输出 `AS`，避免无意义的表达式。

### 6.3.1 表级映射：目标表名可以与源表不同（ADR-0060）

`tables[].sinkTable` 是自由的 `db.table`：**表名可以与源表不同**（`demo.t_busiform` →
`ods.t_order_master`），只有**库**必须等于目标数据源配置的库（否则 400）。

```yaml
route:
  - source-table: "demo.t_busiform"
    sink-table: "ods.t_order_master"
```

- 引擎支持且有测试（`sink-table: ods.dwd_orders`）；**历史补数、核对、多余键修复都按同一个
  `route.sinkTable()` 读写**，所以改名在实时与补数两条链路上一致生效；
- 界面入口（2026-12-10 起）：任务弹窗每张表下有「目标表」**下拉**，选项来自
  `GET /datasources/{sinkId}/tables`（已过滤 VIEW），**库名前缀只读**、默认与源表同名；
  清单读不到时退化为手输并提示原因；
- **同一任务内不允许两张源表指向同一张目标表**（引擎校验 `route.sink-table 重复`，保存 400）。
  多源合并成一张宽表属 ETL，不在本平台范围；跨任务"各写不同列"见 §4.x；
- 目标表仍需**事前在 Doris 建好**：平台不执行任何目标库 DDL（建表策略见 §8 与
  [DEPLOY-CROSS-NET](DEPLOY-CROSS-NET.md) 的坑 2）。

## 7. 任务运行接口（T006）

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/tasks/{id}/submit` | 提交当前版本到 Flink 集群（body 可带 `savepointPath`） |
| POST | `/api/v1/tasks/{id}/resume` | 从保存点恢复（必须带 `savepointPath`） |
| GET | `/api/v1/tasks/{id}/runs` | 运行记录（倒序） |
| GET | `/api/v1/runs/active` | 当前活跃运行（列表标记用，不查 Flink） |
| POST | `/api/v1/runs/refresh` | 批量刷新活跃运行（查 Flink 并落库） |
| GET | `/api/v1/runs/{runId}` | 运行详情 |
| POST | `/api/v1/runs/{runId}/refresh` | 刷新单个运行状态 |
| POST | `/api/v1/runs/{runId}/stop` | 优雅停止（触发保存点） |
| POST | `/api/v1/runs/{runId}/cancel` | 立即取消（不等保存点；**STOPPING 时也允许**，即「强制取消」） |

### 7.1 运行状态

| 状态 | 含义 |
|---|---|
| `QUEUED` | 已受理，集群 slot 不足，排队等待（B01）。可取消、可手动重试提交 |
| `SUBMITTING` | 已发起提交，尚未拿到 jobId |
| `RUNNING` | 集群中运行（含 INITIALIZING / RESTARTING） |
| `STOPPING` | 已发出停止/取消请求，等待收敛 |
| `STOPPED` | 优雅停止后的终态（Flink `FINISHED` + 我们发过停止） |
| `CANCELED` | 被取消 |
| `FAILED` | 提交失败或运行失败 |
| `FINISHED` | 自然结束（流作业一般不会出现） |

### 7.1.1 排队与容量（B01）

- 提交前查 `GET /overview` 的 `slots-available` 与平台配额，不足则落 `QUEUED`（默认行为）；
- 排队按**插入顺序**推进（FIFO，不插队：队首进不去则整体等待）；
- 定时器每 `queue-interval-seconds`（默认 20s）推进；也可手动 `POST /engine/queue/drain`；
- 提交时若 Flink 仍报资源不足，run 退回 `QUEUED`（不记 FAILED）；
- 关闭排队（`queue-enabled=false`）时容量不足直接 409，并给出「需要 X / 可用 Y」。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/engine/capacity` | 集群容量与排队情况（界面横幅/排障） |
| GET | `/api/v1/engine/settings` | 引擎准入策略（生效值 + 默认值 + 被改过的项） |
| PUT | `/api/v1/engine/settings` | 修改准入策略（仅 ADMIN，写审计 `ENGINE_SETTINGS_UPDATE`） |
| POST | `/api/v1/engine/queue/drain` | 手动推进队列，返回本次提交数 |
| POST | `/api/v1/runs/{runId}/retry` | 手动重试排队中的运行 |
| POST | `/api/v1/tasks/{id}/resume` | 从保存点恢复（B14：支持 `file://`/`hdfs://`/`s3://` 等） |

### 7.2 安全与幂等约定

1. **同一任务最多一个活跃运行**：服务端检查 + 数据库部分唯一索引（`WHERE status IN ('SUBMITTING','RUNNING','STOPPING')`）双保险；
2. **提交瞬间才解密密码**：YAML 写入权限 600 的临时文件，提交后立即删除（进程崩溃时操作系统临时目录清理兜底）；
3. **提交失败也留记录**：返回 201 + `status=FAILED` + 脱敏 `message`，而不是只给一个错误码；
4. **未配置引擎明确拒绝**：`dataark.engine.*` 未配置时返回 409，不产生假 run；
5. **server-id 冲突检测**：其他任务当前版本占用同一 `server-id` 区间时拒绝提交（MySQL CDC 的 server-id 必须唯一）；
6. **重复停止被拒**：`STOPPING` 状态再次 stop 返回 409，避免重复触发保存点；
7. Flink 1.20 的优雅停止是 `POST /jobs/{id}/stop`（`?mode=stop` 已移除，PATCH 会 404）。

### 7.3 引擎配置

```yaml
dataark:
  engine:
    flink-cdc-home: /opt/flink-cdc-3.7.0        # bin/flink-cdc.sh 所在目录
    flink-home: /opt/flink                       # 传给 --flink-home
    flink-rest-url: http://127.0.0.1:8081        # 状态/停止走 REST
    jars:                                        # 随作业分发（--jar）
      - /opt/flink-cdc-3.7.0/lib/mysql-connector-j-8.4.0.jar
    client-options:                              # 额外 CLI 参数
      - -Drest.address=flink-jm
      - -Djobmanager.rpc.address=flink-jm
    submit-timeout-seconds: 180
    savepoint-directory: file:///tmp/savepoints   # drain=true 时必填，缺失 Flink 返回 400
    queue-enabled: true                 # slot 不足时排队（false 则直接拒绝）
    queue-interval-seconds: 20          # 排队推进间隔
    slot-budget: 4                      # 平台可用 slot 上限，留空=用集群实际可用
    max-parallelism-per-task: 64        # 单任务并行度上限
```

三个关键路径（flink-cdc-home / flink-home / flink-rest-url）任一为空即视为「引擎未配置」。

## 9. 历史补数接口（T007）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/tasks/{id}/backfills` | 补数作业列表（倒序） |
| POST | `/api/v1/tasks/{id}/backfills` | 创建（只规划分片，`status=PLANNED`）；**同任务不同表可排队**，同表重复建 409 |
| GET | `/api/v1/backfills/{jobId}` | 作业详情（含进度） |
| GET | `/api/v1/backfills/{jobId}/shards` | 分片列表（predicate/状态/行数/错误） |
| POST | `/api/v1/backfills/{jobId}/start` | 开始或继续（跳过已成功分片）；该任务已有 RUNNING 时 409（自动排队中） |
| POST | `/api/v1/backfills/{jobId}/cancel` | 取消（未执行分片 `SKIPPED`，已完成不回滚） |
| POST | `/api/v1/backfills/{jobId}/retry-failed` | 只重试失败分片 |

### 9.1 分片规则

| 模式 | 切分 | 区间语义 |
|---|---|---|
| `KEY` | 整型主键按 `start + width*i/n` | 左闭右开，末片收口到 `rangeEnd` |
| `TIME` | 时间列按秒比例 | 同上，字面量固定 `yyyy-MM-dd'T'HH:mm:ss` |

- 分片数 1–256，区间长度必须 ≥ 分片数（否则 400）；
- 分片在创建时一次性落库，执行只推进状态（可复现、可续跑）。

### 9.2 幂等与安全

1. **单分片 label 固定**：`dataark_bf_<jobId>_<shardIndex>`，重试复用同一 label；
   Doris 返回 `Label Already Exists` 视为已写入（0 行），因此重试**不会产生重复行**；
2. `Publish Timeout`（已入库未可见）按成功处理；
3. 源端只读：`SELECT 白名单列 FROM db.table WHERE 平台生成的 predicate`，连接 `readOnly=true`；
4. predicate 只由白名单标识符 + `long`/`LocalDateTime` 字面量生成，不接受外部 SQL 片段；
5. 密码只在执行时解密，不落库、不进日志与响应。

### 9.3 与实时同步的关系

补数不负责与 CDC 协调。**同一区间若同时被实时任务写入，可能互相覆盖**（见 DEVELOPMENT-PROGRESS.md 附录 A B07）；
当前建议补数前先停实时任务，T008 必须给出并发写入的版本策略（B05/B07）。

## 10. 前端契约策略

- 每个接口调用都经过 `unwrap()`：`code !== "OK"` 或缺少 `data` 视为契约错误，
  由 `ApiError` 携带 `kind/status/code/fieldErrors`，表单据此逐字段展示；
- 健康检查单独校验 `data.status`，避免把契约漂移渲染成“健康”；
- T002 仍为手写薄客户端；后续若接入 OpenAPI 代码生成，生成物需纳入版本管理并保留同等校验。

## 11. 数据核对接口（T008）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/tasks/{id}/reconciliations` | 历次核对（倒序） |
| POST | `/api/v1/tasks/{id}/reconciliations` | 创建（只落库，`status=PENDING`） |
| GET | `/api/v1/reconciliations/{jobId}` | 结果（四类差异分开） |
| POST | `/api/v1/reconciliations/{jobId}/start` | 执行（**全部重来**：清空所有片与样本） |
| POST | `/api/v1/reconciliations/{jobId}/retry` | 断点续跑：**只重跑没成功的片**，成功片与样本保留（B21） |
| GET | `/api/v1/reconciliations/{jobId}/shards` | 片级进度与结果（B21） |
| GET | `/api/v1/reconciliations/{jobId}/diffs` | 差异样本（`kind` 可筛，`limit` 默认 100） |
| GET | `/api/v1/reconciliations/{jobId}/schema-diffs` | 表结构差异明细（B22） |

### 10.8 状态自动收敛（B02，ADR-0027）

平台每 30 秒巡检一次**活跃**运行（`SUBMITTING`/`RUNNING`/`STOPPING`），把状态与 Flink 对齐：

| 巡检发现 | 平台行为 | 审计 |
|---|---|---|
| Flink 侧 FAILED | run → `FAILED`，消息写 `Flink 状态：FAILED` | `TASK_RUN_FAILED`（**只在状态变化那次写**） |
| Flink 侧 CANCELED/FINISHED | run → `CANCELED`/`STOPPED` | 不额外写（用户取消已由 `TASK_CANCEL` 记过） |
| 有 `savepointTriggerId` 且无路径 | 查保存点结果，补回路径 | 成功 `TASK_SAVEPOINT_READY` / 失败 `TASK_SAVEPOINT_FAILED` |

配置：

| 键 | 默认 | 说明 |
|---|---|---|
| `dataark.engine.status-poll-enabled` | `true` | 关闭后回到「只能手动刷新」的旧行为 |
| `dataark.engine.status-interval-seconds` | `30` | 巡检间隔 |
| `dataark.engine.savepoint-wait-seconds` | `15` | 停止时同步等待保存点的上限（超时交给巡检续查） |

手动接口仍然保留（巡检是兜底，不是替代）：

```bash
curl -s -X POST -H "Authorization: Bearer $TOKEN" localhost:8080/api/v1/runs/refresh | jq '.data[].status'
```

### 10.8.2 容量与排队（B16，ADR-0032）

`GET /api/v1/engine/capacity` 在 slot 之外同时报内存/CPU：

| 字段 | 含义 |
|---|---|
| `slotsTotal` / `slotsAvailable` | 集群 slot 总数 / 空闲数 |
| `slotBudget` / `slotsInUse` | 平台配额（0=不限）/ 平台已占用 |
| `queuedRuns` | 排队中的 run 数 |
| `cpuCores` | 集群核数合计（0 = 未取到） |
| `physicalMemoryMb` / `freeMemoryMb` | 集群物理内存 / **未分配**内存（MiB） |
| `minFreeMemoryMb` | 准入要求的内存余量下限（0 = 不按内存限制） |
| `memoryKnown` | 内存维度是否取到；`false` 时界面应显示「未评估」，**不要显示 0** |

准入判定（提交时）：`slot 足够` **且** `freeMemory >= minFreeMemoryMb`。
内存取不到时降级为只看 slot，并在 `message` 里注明。

配置：

| 配置 | 默认 | 说明 |
|---|---|---|
| `dataark.engine.min-free-memory-mb` | 512 | 准入内存余量下限；0 = 不限制 |
| `dataark.engine.queue-timeout-seconds` | 3600 | 排队超时；0 = 不超时 |

排队语义：

- 排队顺序由**显式序号** `queue_seq` 决定（入队时 `MAX+1`），不再依赖 SQLite 的 `rowid`；
- 运行记录里的 `queueSeq` 让用户知道"我排第几"；
- 超过超时上限的排队记录被标 `FAILED`，消息写明等待秒数与上限，并写 `TASK_QUEUE_TIMEOUT` 审计。

### 10.8.3 准入策略的运行时覆盖（ADR-0041）

上表那几项配置以前只能改 `application.yml` + 重启，而重启会让所有登录会话失效（B37）。
现在可在「引擎设置」页修改，**下一次提交/排队推进即生效**：

| 键（`engine_setting.setting_key`） | 作用 | 默认 |
|---|---|---|
| `slot-budget` | 平台可用 slot 上限（空串 = 不限） | 无（不限） |
| `min-free-memory-mb` | 准入内存余量下限 | 512 |
| `queue-enabled` | slot 不足时是否排队 | `true` |
| `queue-interval-seconds` | 排队推进节流间隔 | 20 |
| `queue-timeout-seconds` | 排队超时 | 3600 |
| `max-parallelism-per-task` | 单任务并行度上限 | 64 |

约定：

1. **只存与默认值不同的项**。保存时与默认值相同的项会被删除覆盖行，
   因此「改回默认」= 恢复跟随 `application.yml`，以后改 yml 依然生效；
2. 优先级是 **库覆盖 > yml**；排障时先看 `GET /api/v1/engine/settings` 的 `overridden`；
3. 库里的值被改坏（非整数/非布尔）时**按默认值处理并告警**，不会让提交全部失败；
4. 读：所有登录用户；写：仅 ADMIN（改大上限等于放开集群资源闸门）。
5. **改这里不会增加集群 slot**。真实 slot 数由 Flink 部署决定，需要扩容请改
   `taskmanager.numberOfTaskSlots` 或增加 TaskManager。

### 10.8.1 「暂停实时 → 补数 → 恢复」编排（B18，ADR-0031）

没有 sequence 列的任务不允许实时与补数并发写（ADR-0014 实测会回退）。手工串三步容易停在中间
（停了忘了起 / 补数没完就起实时），编排把这三步变成可恢复、失败有补偿的状态机。

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/tasks/{id}/orchestrations` | 创建（**PENDING，不执行**；body 同补数创建参数） |
| GET | `/api/v1/tasks/{id}/orchestrations` | 该任务的编排记录 |
| GET | `/api/v1/orchestrations/{id}` | 单条编排 |
| POST | `/api/v1/orchestrations/{id}/confirm` | 确认并开始（第一步是停实时） |
| POST | `/api/v1/orchestrations/{id}/cancel` | 取消（同时取消补数并恢复实时） |
| POST | `/api/v1/orchestrations/{id}/retry-resume` | 恢复失败后重试 |

状态机：

```
PENDING → PAUSING → PAUSED → BACKFILLING → BACKFILL_DONE → RESUMING → SUCCEEDED
                ↘ FAILED_BACKFILL（补数失败，但实时已恢复，不断流）
                              ↘ FAILED_RESUME（恢复失败：同步未运行，需人工介入）
        ↘ CANCELED（取消也会恢复实时）
```

**关键语义**：

- **创建不等于执行**：`PENDING` 不发任何请求，必须显式 `confirm` 才会停生产同步；
- **失败必补偿**：只要停过实时，补数失败/取消都会尽力恢复实时
  （「补数没跑成」可重跑，「同步一直停着」是静默断流）；
- **恢复优先用保存点**：暂停时拿到保存点就续跑，不重做全量快照；
- **`FAILED_RESUME` 是唯一需要立刻介入的状态**：消息里写明"实时同步当前未运行"。

返回的编排视图包含 `active`（布尔）与 `status`。`active` 是**服务端计算好的**字段
（`terminal()` 的取反），前端据此轮询进度与启用「取消」；它不是由状态字符串在前端推导，
避免两边判断漂移。B63 发现的缺陷正是它一度没被序列化（record 普通方法不进 JSON），
导致进行中的编排「取消」按钮一直禁用——现由 `OrchestrationApiTest` 与契约测试守住。

```bash
# 1) 创建（不执行）
curl -s -X POST -H "Authorization: Bearer $T" -H 'Content-Type: application/json' \
  localhost:8080/api/v1/tasks/task_ab/orchestrations \
  -d '{"tableName":"orders","mode":"KEY","rangeColumn":"id","rangeStart":"1","rangeEnd":"1000001"}'
# 2) 看一眼参数没问题 → 确认
curl -s -X POST -H "Authorization: Bearer $T" localhost:8080/api/v1/orchestrations/orc_xxx/confirm
# 3) 轮询进度
curl -s -H "Authorization: Bearer $T" localhost:8080/api/v1/orchestrations/orc_xxx | jq '.data|{status,message}'
```

配置：`dataark.orchestration.enabled`（默认 true）、`dataark.orchestration.interval-seconds`（默认 10）。

> 产品界面入口：运行记录弹窗 →「补数编排」区块（B62）。界面同样分两步：
> 「创建（待确认）」→「确认开始（将停止实时同步）」，避免一键就把生产同步停掉。

### 10.9 保存点管理（B03，ADR-0028）

保存点按 **path** 登记（不再只是某个 run 的字段——否则下一次运行覆盖字段，
文件还在却没人知道）。三个接口：

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/tasks/{id}/savepoints` | 某任务的保存点清单 |
| GET | `/api/v1/savepoints` | 所有 `ACTIVE` 保存点（供清理评估） |
| DELETE | `/api/v1/savepoints/{id}` | 删除（由 Flink `/savepoint-disposal` 执行） |

```json
{"id":1,"taskId":"task_ab","runId":"run_cd","path":"hdfs://nn:8020/flink/sp/savepoint-1",
 "status":"ACTIVE","message":null,"createdAt":"2026-11-25T05:00:00Z","deletedAt":null,
 "inUse":false}
```

规则：

- `status`：`ACTIVE`（可用）/ `DELETING`（异步删除中）/ `DELETED` / `FAILED`；
- `inUse=true`（正被活跃运行引用）**不能删**——删了下次升级可能无法回滚；
- 删除顺序是「先调 Flink 再标记」：`file://` 路径删除后平台会**复查目录**，
  目录仍在则返回 409 且状态不标 `DELETED`（不谎报）；分布式路径只如实说「无法复查」；
- **不做自动清理**：保存点就是恢复点，平台只给清单，删不删由人决定。

### 10.10 保存点路径（B14，ADR-0026）

`POST /tasks/{id}/resume` 的 `savepointPath` 与 `dataark.engine.savepoint-directory` 都遵循同一套规则：

| scheme | 说明 | 平台能否预检内容 |
|---|---|---|
| `file:` | 本机目录；平台**真的**查目录与 `_metadata` 标志文件 | 能 |
| `hdfs:` / `viewfs:` | 需 Flink `flink-fs-hadoop` 插件 | 不能（只查本机插件是否存在） |
| `s3:` / `s3a:` / `oss:` / `cosn:` / `wasb(s):` / `abfs(s):` / `gs:` | 需对应 Flink 文件系统插件 | 不能 |

**格式错误一律 400**（`永远错的输入`）：无 scheme 的裸路径、未知 scheme、
`hdfs:/path`（缺 authority）、含控制字符。

**可达性只提示，不阻断**：平台无法确定 Flink 跑在本机还是远程集群/容器，
硬拦会把合法部署挡在门外。预检结论会出现在 run 消息里
（`已提交：…（保存点预检：<结论>）`），例如：

```
已提交：Job ID: 9f2c…（保存点预检：Flink 缺少 s3 文件系统插件：flink-s3-fs-hadoop；
请把 flink-s3-fs-hadoop-<flink版本>.jar 解压到 $FLINK_HOME/plugins/s3-fs-hadoop/ 后重启集群…）
```

停止（`POST /runs/{id}/stop`）会把 Flink **实际写出**的保存点路径记录到 run 的 `savepointPath`：

```json
{"code":"OK","data":{"id":"run_ab12","status":"STOPPING",
  "savepointPath":"hdfs://nn:8020/flink/savepoints/savepoint-3022b9-a5a72ba11b5b",
  "savepointTriggerId":"5f3c…（32 位十六进制）",
  "message":"已停止，保存点：hdfs://nn:8020/flink/savepoints/savepoint-3022b9-a5a72ba11b5b"}}
```

保存点仍在生成（超过 `dataark.engine.savepoint-wait-seconds`，默认 15 秒）时
`savepointPath` 为空、消息写「仍在生成（triggerId=…）」——**不谎报成功，也不判失败**，
刷新该 run 即可看到后续结果。

### 10.11 配置升级「先起后停」切换（B04，ADR-0036）

升级任务配置时过去只能「先停再起」，窗口内该表停止同步。切换把顺序反过来：
**新版本先起 → 稳定一段时间 → 再优雅停止旧作业**，窗口内始终至少有一个作业在同步。

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/tasks/{id}/switchovers` | 创建（**PENDING，不启动作业**；body 可带 `settleSeconds`） |
| GET | `/api/v1/tasks/{id}/switchovers` | 该任务的切换记录 |
| GET | `/api/v1/switchovers/{id}` | 单条切换 |
| POST | `/api/v1/switchovers/{id}/confirm` | 确认并开始（第一步是启动新版本） |
| POST | `/api/v1/switchovers/{id}/cancel` | 取消（停新作业，**旧作业继续同步**） |

状态机：

```
PENDING → STARTING_NEW → RUNNING_BOTH → DRAINING_OLD → SUCCEEDED
              │                │
              └── 新作业失败 ───┴──▶ ABORTED（旧作业继续跑）
DRAINING_OLD 超时未停净 ──▶ FAILED（两个都在写，必须人工）
```

**关键语义**：

- **硬前提：必须配置 `sequenceColumn`**。双跑期间两个作业写同一张表，没有 sequence 保护时
  迟到的旧值会覆盖新值（ADR-0013/0014 实测）。未配置返回 409 并给出两条出路：
  ① 配 sequence 后重试；② 仍用「先停再起」（并明说会有空窗）；
- **创建不等于执行**：`PENDING` 不启动任何作业，`confirm` 才会提交新版本；
- **失败方向永远安全**：新作业提交失败/挂掉/被取消都是 `ABORTED`，旧作业继续同步；
  只有「旧作业已在停但停不干净」才是 `FAILED`；
- **`DRAINING_OLD` 之后不能取消**（409）：此时取消会让两个作业都停下 = 主动断流；
- **settle 是下界不是证明**：`settleSeconds`（默认 120，`dataark.switchover.default-settle-seconds`）
  只保证「新作业已 RUNNING 这么久」，不等于已精确追平 binlog 位点；真实追平判定需要引擎侧指标。

```bash
# 1) 改完任务配置（产生 v2）后创建切换（不执行）
curl -s -X POST -H "Authorization: Bearer $T" -H 'Content-Type: application/json' \
  $API/tasks/$TASK/switchovers -d '{"settleSeconds":120}'
# 2) 确认（这一步才启动新版本，旧作业不动）
curl -s -X POST -H "Authorization: Bearer $T" $API/switchovers/$SW/confirm | jq '.data|{status,newRunId}'
# 3) 轮询：RUNNING_BOTH → DRAINING_OLD → SUCCEEDED
curl -s -H "Authorization: Bearer $T" $API/switchovers/$SW | jq '.data|{status,message,active}'
```

配置：`dataark.switchover.default-settle-seconds`（默认 120）、`old-stop-timeout-seconds`（默认 180）、
`interval-seconds`（默认 10）、`enabled`（默认 true）。

> **已知限制**：双跑期间集群资源与该表写入量都是两倍；无自动回滚（要回退就再切换一次）；
> 未做「同一张表被两个不同任务写」的互斥；**界面入口尚未实现**（当前用 API 发起）。

### 10.12 多余键修复（B29，ADR-0037）

核对会把差异分成四类：**缺失键**（→ 补数）、**字段差异**（→ 重同步）、**多余键**、数量。
多余键指「目标端有、源端已没有」——只能删除，所以这是唯一会**删生产数据**的接口族。

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/tasks/{id}/repairs` | 创建计划（**一行都不删**；body 需 `reconcileJobId` + `reason` + `acknowledgeDestructive:true`）。`201`=新建，`200`=复用同一核对作业已有的待确认计划（幂等重试） |
| GET | `/api/v1/tasks/{id}/repairs` | 该任务的修复记录 |
| GET | `/api/v1/repairs/{id}` | 单条修复（含快照样本、跳过数） |
| POST | `/api/v1/repairs/{id}/confirm` | 确认并执行删除（**执行前再复核一次**） |
| POST | `/api/v1/repairs/{id}/cancel` | 取消计划（未删除任何数据） |

状态：`PENDING` → `SUCCEEDED` / `FAILED`；人工取消为 `CANCELED`。

**四条安全语义（都是刻意的，不要"优化"掉）**：

1. **计划不删数据**：`POST /tasks/{id}/repairs` 只复核 + 落快照 + 返回预览，
   删除必须再调 `confirm`。删生产数据不该发生在一个"填参数"的请求里；
2. **批准落在请求里**：必须 `acknowledgeDestructive=true` 且 `reason` 非空（≤200 字符），
   缺任一项 400。`reason` 会进审计——它回答"为什么删"；
3. **执行前再复核**：确认时重新扫描，只删「计划时多余 **且** 此刻仍多余」的键；
   源端已经补回来的键计入 `skippedKeys`，**一个都不删**。
   若全部不再多余 → 返回 `SUCCEEDED` 且 `deletedRows=0`（这是正确结果，不是失败）；
4. **删前留快照，但不自动回滚**：快照（键 + 映射列值）存库供人工追溯与手工回补；
   自动回滚是反向写入，会带回序覆盖问题（ADR-0013/0014），所以文案始终写"不可自动回滚"。

**拒绝条件（409）**：核对未成功完成 / 核对 `truncated=1`（未完整核对）/ 核对无多余键 /
复核扫描触顶 / 复核已无多余键 / 键不是整数（B28 未关闭）/ 已有**别的核对作业**发起的待确认修复。

**幂等与耗时**（0.2.8 起）：建计划要重新扫两侧全表，大表几十秒到几分钟。同一 `reconcileJobId`
重复提交**不是冲突**——返回已有的那份 `PENDING` 计划（`200`，不重新复核、不多出记录）；
只有「已有另一份基于别的核对的待确认计划」才回 409，错误消息里带 `repairId` 与 `reconcileJobId`，
便于直接 `GET /api/v1/tasks/{id}/repairs` 找到并 `cancel` 它。
并发重复提交由 `sync_repair_job` 的部分唯一索引兜底，不会 500。

```bash
# 1) 建计划（不删；看清要删哪些键）
curl -s -X POST -H "Authorization: Bearer $T" -H 'Content-Type: application/json' \
  $API/tasks/$TASK/repairs -d '{
    "reconcileJobId":"rec_xxx",
    "reason":"目标端存在源端已删除的历史订单，运营确认清理",
    "acknowledgeDestructive":true}' | jq '.data|{id,status,plannedKeys,snapshotSample}'
# 2) 确认执行（会再复核一次）
curl -s -X POST -H "Authorization: Bearer $T" $API/repairs/$REP/confirm \
  | jq '.data|{status,deletedRows,skippedKeys,message}'
```

配置：`dataark.repair.max-keys`（默认 1000）、`dataark.repair.chunk-size`（默认 500）。

> **删除行数口径（B68，2026-12-08）**：`deletedRows` 是**实际删除的行数**。
> 默认情况下取 Doris 的 `affected rows`；当目标表是非 merge-on-write、或开了
> `enable_mow_light_delete=true` 时（这类表 Doris 会删行却自报 0 行），平台改为
> 「删除前 `SELECT COUNT(*)` 匹配行数」，数值同样真实。响应里的 `message` 与日志会写明口径来源。
>
> **已验证**（真实 Doris 3.1.4）：两种 DELETE 形态（单键 `IN`、组合键 `OR` 展开）的语法与影响行数、
> 500/1000 键批量、三类表的删除行数统计一致。
> **未验证**：删除与实时写入并发时的相互影响；带 `sequenceColumn` 的表。
> **已知限制**：仅整数主键；单次上限 1000 键；分块非原子（失败会留下"删了一部分"的事实，
> `deletedRows` 如实记录）；无自动回滚与自动重试。界面入口在核对结果页的「修复多余键（删除）」，
> 打开时会自动载入该任务已有的待确认计划（超时后不必重新生成）。

### 10.13 作业恢复候选（B69，ADR-0057）

JM（JobManager）重建后作业不会自己回来，平台会把受影响的 run 收敛为 `FAILED` 并写一条
`TASK_RUN_LOST` 审计。本接口给出**可供人工恢复的候选**，是第一块能力（只读）。

```bash
curl -s -H "Authorization: Bearer $T" $API/recovery/candidates \
  | jq '.data[] | {taskName, lostRunId, source, sourcePath, recommendedAction}'
```

响应要点：

| 字段 | 含义 |
|---|---|
| `lostFromStatus` | 丢失前的状态；候选里**恒为** `RUNNING` |
| `source` | 恢复源：`CHECKPOINT` / `SAVEPOINT` / `NONE` |
| `recommendedAction` | `RESUME_FROM_SOURCE`（可从状态接上）/ `NEED_DECISION`（只能全量重扫，需人确认） |
| `versionChanged` | 丢失后任务被编辑过；恢复会按**当前版本**提交，界面必须提示 |
| `notes` | 需要人看见的说明（版本差异、全量重扫代价、checkpoint 由集群解析） |

判定规则（每条都对应一个误报场景，不是随手加的过滤）：

1. 只收 `from_status='RUNNING'` 的丢失——**用户点了停止、作业随后消失**（`STOPPING`）不进候选，
   否则等于平台对抗操作者；
2. 带 `switchoverId` 的 run 不进候选（交给切换状态机收尾）；
3. 该 run 必须是任务**最近一次**运行——恢复成功后新 run 会顶掉它，不会重复出现；
4. 任务当前有活跃/排队 run 时不出现（运维可能已经手工点过一次）；
5. 保存点必须与**当前版本**一致才采用；版本不一致等同「没有恢复源」。

> **界面入口**：`运维中心 → 作业恢复`（A3，`/ops/recovery`）——候选表、创建计划、启动、进度、
> 确认全量重扫都在这个页面；下面的接口说明是同一套能力的程序化入口。
> **已实现并验证**：候选判定、标记落库（幂等）、恢复源优先级、版本差异提示、
> 会话创建/启动/取消/确认全量重扫（后台单线程提交）、前端面板。
> **未验证**：`external_path` 是否真非空（B1）——若为空，「checkpoint 优先级」实际不可用。

#### 10.13.1 两步式：先计划，再执行

```bash
# 1) 创建会话：只落计划，**一行作业都不提交**
curl -s -X POST -H "Authorization: Bearer $T" $API/recovery/jobs | jq '.data|{id,status,total}'
# 2) 启动：后台单线程逐条提交，接口立即返回
curl -s -X POST -H "Authorization: Bearer $T" $API/recovery/jobs/$REC/start | jq '.data.status'
# 3) 看进度
curl -s -H "Authorization: Bearer $T" $API/recovery/jobs/$REC \
  | jq '.data|{status,succeeded,failed,skipped,items:[.items[]|{taskName,source,status,runAfter}]}'
```

为什么分两步：一键恢复是运维动作，**误点一次不该等于把几十个作业同时拉起来**。
与 B29「计划 → 确认 → 执行」同一取舍。

| 接口 | 语义 |
|---|---|
| `POST /recovery/jobs` | 创建会话（`PENDING`）。同一时刻只允许一个未结束会话，已有则 409 |
| `POST /recovery/jobs/{id}/start` | 启动（`PENDING`/`INTERRUPTED` → `RUNNING`），并发点两次只有一次成功 |
| `POST /recovery/jobs/{id}/cancel` | 取消：未执行的置 `SKIPPED`，已提交的不回滚 |
| `POST /recovery/jobs/{id}/items/{itemId}/confirm` | 对 `NEED_DECISION` 确认全量重扫，**必须写 reason** |

#### 10.13.2 明细状态怎么读

| 状态 | 含义 | 要不要管 |
|---|---|---|
| `SUBMITTED` | 已提交并落到 RUNNING | 不用 |
| `QUEUED` | 已提交但容量不足进队列，`drainQueue` 会推进 | 不用，但要知道还要等 |
| `SKIPPED` | 没提交：任务已删、版本在计划后变了、已有活跃 run | 看 `message`，必要时重新建会话 |
| `FAILED` | 提交失败（引擎报错等） | 要看 `message` |
| `NEED_DECISION` | 没有恢复源，或**原来的恢复源已失效**（文件被删/被顶掉），等人确认全量重扫 | **必须人处理**，平台不会自己提交 |

`NEED_DECISION` 的处理：确认前先想清楚代价——全量重扫会**重读整张表**，期间该表数据滞后。
确认时 `reason` 必填，会写进审计（`RECOVERY_FULL_RESTART`）。
确认后该条明细的 `source` 会变成 `FULL_RESTART`——历史里能看出"这一行确实做过全量重扫"，
而不是停在 `NONE` 让人以为是"没源也没动"。

#### 10.13.4 恢复源失效时会自动降级（B2）

提交前平台会对 `file://` 的恢复源做预检（目录 + `_metadata`）。失效时按顺序处理：

1. 来源是 checkpoint → **自动改用同版本保存点**重试（明细 `source` 会改成 `SAVEPOINT`，看得到）；
2. 保存点**也会预检**；两者都失效（或本来就没有保存点）→ 记 `NEED_DECISION`，**不提交**（全量重扫要人确认）；
3. 分布式路径（hdfs/s3）平台查不了，照旧交给 Flink 判断；
4. 兜底：提交后 Flink 仍报状态文件不存在 → 同样记 `NEED_DECISION` 而不是 `FAILED`。

所以看到 `SKIPPED`/`FAILED` 时不必先怀疑状态文件；"状态没了"这一类会明确落在 `NEED_DECISION`
并在 `message` 里写「恢复源已失效」+ 具体原因。

#### 10.13.3 与补数的互斥（B69 决策 5）

任务处于「等待恢复」时，建补数返回 409。原因：作业已被判 LOST（没有活跃 run）、恢复还没提交，
这段空窗期里建补数会与随后的全量重扫同时写同一张 Doris 表。一旦恢复提交出去（哪怕只是 `QUEUED`），
既有的「实时运行中禁止补数」守卫就接管了。

### 11.0 分片核对（B21，ADR-0023）

单次核对的硬上限是 `maxKeys`（上限 50 万）。大表用 `shards` 分片，容量 = `shards × maxKeys`：

```json
{
  "tableName": "orders",
  "keyColumns": ["id"],
  "comparedColumns": ["id", "name"],
  "rangeMode": "KEY",
  "rangeColumn": "id",
  "shards": 10,
  "maxKeys": 500000
}
```

| 参数 | 说明 |
|---|---|
| `shards` | 分片数，1–64，默认 1（等同旧的单次全表核对） |
| `rangeColumn` | **`shards > 1` 时必填**：没有范围列就无法切出互不重叠的区间，平台会明确 400 拒绝 |
| `rangeStart`/`rangeEnd` | 可选。给了就按该区间切；没给则向两侧取 `MIN/MAX` 自动推导（**仅 `KEY` 模式**） |
| `maxKeys` | 含义变为**每片**上限（不是整次上限） |

- `TIME` 模式必须显式给 `rangeStart`/`rangeEnd`：各库返回的时间文本格式不一致，猜格式会静默切错；
- 自动推导会取**两侧并集**：只按源端范围切，会让目标端多出来的行永远不被检查（漏报多余键）；
- 任一片截断 ⇒ 整次 `truncated=true`；任一片失败 ⇒ 作业 `FAILED` 且消息带出**首个失败原因**，
  失败片不计入统计（未知 ≠ 0）。

### 11.1 口径（PRD：数量一致 ≠ 内容一致）

| 字段 | 含义 |
|---|---|
| `sourceRows` / `sinkRows` | 两侧扫描到的行数 |
| `sourceKeys` / `sinkKeys` | 两侧去重后的键数 |
| `missingKeys` | 源端有、目标端没有的键数 |
| `extraKeys` | 目标端有、源端没有的键数 |
| `fieldDiffs` | 两侧同键但字段值不同的**键数**（样本会逐列指出哪一列不同） |
| `truncated` | **true = 未完整核对**（任一片达到 `maxKeys` 上限），结论不能当作一致 |
| `shardCount` | 计划的分片数；片级进度见 `GET /reconciliations/{jobId}/shards` |
| `schemaChecked` | 是否做过**表结构对比**（B22）；`false` 表示读不到结构，**不能当作结构一致** |
| `schemaErrors` | 结构性不兼容条数（缺列/类型族不同）；>0 时结论不会是 `SUCCEEDED` |
| `schemaWarnings` | 容量收窄条数（长度/精度/整数位）；仅提示，不改变状态 |

### 11.4 表结构对比（B22，ADR-0024）

核对执行前，比对**映射列**在两侧的实际类型。`ERROR` 与 `WARNING` 的区别是刻意的：

| 级别 | 触发条件 | 对结论的影响 |
|---|---|---|
| `ERROR` | 映射列在某侧不存在；类型族不同且非明确加宽 | 结论不会是 `SUCCEEDED` |
| `WARNING` | 同族但目标更窄（字符串长度 / DECIMAL 精度·小数位 / 整数位宽 / 时间小数位） | 不变（只在消息里提示） |
| 不报 | 同族且目标不更窄；明确加宽（`int → decimal`、`boolean ↔ tinyint(1)`） | — |

只报有风险的差异，否则告警会被无视。`GET /reconciliations/{jobId}/schema-diffs` 返回：

```json
{
  "code": "OK",
  "data": [
    {
      "severity": "WARNING",
      "reason": "PRECISION_LOSS",
      "columnName": "note",
      "sourceColumn": "note",
      "sinkColumn": "note",
      "sourceType": "varchar(64)",
      "sinkType": "varchar(8)",
      "message": "目标列容量比源列窄（长度 64 → 8）：源 varchar(64) → 目标 varchar(8)，超长/高精度数据可能被截断或导入失败"
    }
  ],
  "traceId": "..."
}
```

`reason` 取值：`MISSING_IN_SOURCE` / `MISSING_IN_SINK` / `TYPE_MISMATCH` / `PRECISION_LOSS`。

两条容易踩的行为：

1. **读不到表结构不阻断核对**，但结论写「未做表结构检查」，且 `schemaChecked=false`
   —— 不能让用户以为类型也验证过了；
2. **缺列时真实结论是 `FAILED`**：目标表没这一列，连数据扫描都做不了（Doris 报
   `Unknown column`）。此时消息把「结构不兼容」作为根因**前置**提示，而不是让用户
   从一长串读取错误里自己猜。
| `sequenceProtected` | 任务是否配置 sequence 列；未配置时结论附带乱序/并发写入提示（ADR-0013/0014） |

### 11.2 校验与安全

1. 表必须在任务配置里；键列/比对列必须在**该表可用的目标列**里。
   任务未配置字段映射（`columns` 为空，全列直通）时，平台按**目标表全部列**展开同名映射
   再校验，并在创建时把展开结果写进 `comparedColumns`（见
   [ADR-0040](ADR/ADR-0040-passthrough-reconcile-columns.md)）；目标表结构读不到时直接 400，
   不猜列名；
2. **键列必须包含在比对列里**，否则「同键不同内容」永远发现不了；
3. 两侧只执行一条 `SELECT`（列名白名单 + 反引号），连接 `readOnly=true`；
4. 范围条件复用补数分片规划器（同一套注入防护）；
5. 扫描 SQL 带 `LIMIT maxKeys+1`：多取一条即判定截断，**不会假装通过**。

### 11.3 值规范化

`1.50` == `1.5`、`1` == `1.0`、`Timestamp` == 同刻 `LocalDateTime`、`byte[]` 转 Base64；
但 `null` ≠ `""`（真实差异）。原则是「不制造假差异」，漏报由样本原文兜底。

## 12. Kettle 迁移接口（T009）

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/migrations` | 上传 `.kjb` / `.ktr` / `.zip`（multipart，字段名 `file`） |
| GET | `/api/v1/migrations?limit=` | 历次解析记录（倒序） |
| GET | `/api/v1/migrations/{id}` | 单条记录（报告 + 草稿） |

### 12.1 语义

- **只读解析，绝不执行**：文件里的 SQL 只做文本分析（取表名/列名），Shell/JavaScript/Java 一律不执行，原文也不回显；
- 上传只产出「迁移报告 + TaskSpec 草稿」，**不会创建任务**；建任务仍需走 `POST /tasks`（含校验与版本化）；
- zip 内多个 `.kjb/.ktr` 会逐个解析并返回多条记录（解析失败的那条也会留痕，不会被静默丢弃）。

### 12.2 安全边界（全部返回 400 并说明原因）

| 输入 | 结果 |
|---|---|
| 含 `<!DOCTYPE>`（XXE / 外部实体 / SSRF 载体） | 拒绝：`文件未通过安全检查` |
| zip 条目含 `../` / 绝对路径 / 盘符 / 反斜杠 | 拒绝：`Zip Slip` |
| zip 单条目解压 > 5MB、总量 > 20MB、条目数 > 200 | 拒绝：`文件超出限制` |
| zip 内嵌套 `.zip` | 拒绝：`不允许嵌套压缩包` |
| XML > 5MB、嵌套 > 100 层、节点 > 10 万 | 拒绝：`文件超出限制` |
| 扩展名不在白名单 | 拒绝：`只接受 .kjb / .ktr / .zip` |

上传体积上限：单文件 20MB、请求总量 25MB（`spring.servlet.multipart`）。

### 12.3 报告字段怎么读

| 字段 | 含义 |
|---|---|
| `migratable` | 是否**可全自动**迁移（无不支持步骤 + 映射完整）。`false` 不等于失败，而是「需要人工」 |
| `unsupported` | 不支持的步骤数；每一步的 `reason` 说明为什么（脚本/命令/HTTP/复杂步骤） |
| `tables[].sourceTable` | 为 `null` 表示**无法自动确定**（JOIN/子查询等），需要人工填——平台不猜表名 |
| `tables[].needsManualFix` | 该表映射是否有缺失项 |
| `warnings[]` | 必须让用户知道的点（链路拆分、无法拆分、通配符列、作业不迁移等） |
| `draft` | TaskSpec 草稿（建议值 + 注意事项），仅供参照 |

### 12.3.2 多表链路怎么拆（B25，ADR-0030）

一个 KTR 里常有多条互不相干的链路。平台按**跳线连通分量**拆分，结果就是 `tables[]` 的条数：

| KTR 形状 | `tables` | 说明 |
|---|---|---|
| 一读一写 | 1 条 | 常规情况 |
| 一读多写（同一源写多个目标） | **N 条** | 确定可拆：每条各用自己写入步骤的字段映射 |
| 两条独立链路（A→B、C→D） | **2 条** | 按 `<order><hop>` 分组，不给无关步骤配对 |
| **两读一写（JOIN/合并）** | **0 条** | **拒绝拆分**：拆开会把关联结果错写成单表直连；`warnings` 里明确说明需人工拆任务 |

**`tables` 为空不一定是有问题**：可能是"多读一写无法拆"，看 `warnings` 里的原因。

多映射时草稿的 `draft.notes` 会带一句「平台一个任务一张表，请分别建任务」：
平台的任务模型是一任务一张表，**不会**因为草稿有 2 条映射就建出写两张表的任务。

> 缺 `<order>` 跳线的文件（部分工具导出时会丢）无法按链路分组：
> 平台退化为"整组一起看"，仍能识别一读多写，但会提示人工确认任务边界。

### 12.3.1 按草稿建任务（B27）

平台**不提供**「后端一键建任务」接口：草稿里没有 datasourceId，硬猜会产出接错库的任务。
实际流程是前端预填：

1. 迁移页点「按草稿建任务」→ 跳 `/tasks?draftFrom=<migrationId>`；
2. 任务页按 id 取草稿，按 `sourceHostHint` 匹配源数据源、按库名补全表名；
3. 打开新建任务弹窗，预填能确定的部分，并在顶部列出草稿的注意事项；
4. 用户确认后走正常 `POST /tasks`（保留校验、serverId 分配与版本不可变）。

匹配不到数据源时留空并提示，**不猜**。

### 12.4 支持范围

支持 `TableInput`（读）、`TableOutput`/`InsertUpdate`（写）、`SelectValues`/`Dummy`（透传）；
其余步骤标记为不支持。当前只生成**单表直连**草稿，多表/多目标需人工拆分（见 DEVELOPMENT-PROGRESS.md 附录 A B25）。

## 13. 审计查询接口（B11）

> 设计见 [ADR-0022](ADR/ADR-0022-audit-query.md)。**仅 ADMIN 可访问**，
> 匿名 401、OPERATOR/VIEWER 403。

### 13.1 `GET /api/v1/audit-logs`

按条件分页查询，按 `created_at` 倒序（同一时刻用 `id` 倒序兜底，保证翻页稳定）。

| 参数 | 类型 | 说明 |
|---|---|---|
| `actor` | string | 操作者，**精确匹配**（登录用户名 / `system` / `anonymous`） |
| `action` | string | 动作，精确匹配（如 `DATASOURCE_CREATE`） |
| `objectType` | string | 对象类型，精确匹配（如 `task`） |
| `objectId` | string | 对象 id，精确匹配 |
| `result` | `SUCCESS`\|`FAILED` | 结果 |
| `from` / `to` | ISO-8601 时刻 | 时间范围，**闭区间**，UTC，如 `2026-11-24T00:00:00Z` |
| `keyword` | string | `detail` 子串匹配（`%`、`_` 按字面量处理） |
| `page` | int | 页码，从 1 开始，默认 1 |
| `size` | int | 每页条数，默认 50，**上限 200** |

空串等同于不传（不筛选）。任一非法参数返回 400，**不静默忽略**。

```json
{
  "code": "OK",
  "message": "ok",
  "data": {
    "items": [
      {
        "id": 128,
        "actor": "zhangsan",
        "action": "DATASOURCE_CREATE",
        "objectType": "datasource",
        "objectId": "ds_ab12",
        "result": "SUCCESS",
        "detail": "type=MYSQL,name=业务库",
        "createdAt": "2026-11-24T11:32:47.123456789Z"
      }
    ],
    "page": 1,
    "size": 50,
    "total": 137
  },
  "traceId": "..."
}
```

`total` 是**满足条件的总数**，与 `items.length` 无关；超出末页时 `items` 为空数组但 `total` 仍正确。

### 13.2 `GET /api/v1/audit-logs/actions`

返回库中实际出现过的动作清单（去重、按名排序），供前端筛选下拉。
加载失败时可退化为手工输入，不影响主查询。

```json
{ "code": "OK", "data": ["BACKFILL_CREATE", "DATASOURCE_CREATE", "LOGIN_FAILED"], "traceId": "..." }
```

### 13.3 越权拒绝事件（B42，ADR-0025）

被拒绝的越权访问也会写入审计（`action=ACCESS_DENIED`, `result=FAILED`）：

| 字段 | 值 |
|---|---|
| `actor` | 服务端会话用户名（绝不来自请求头/请求体） |
| `action` | `ACCESS_DENIED` |
| `objectType` | `endpoint` |
| `objectId` | `方法 路径`，如 `POST /api/v1/tasks`（**不含 query string**） |
| `detail` | `reason=ROLE_READ_ONLY;count=21;windowSec=60` |

采样规则：同一「操作者+方法+路径+原因」在 60 秒窗口内**只落一行**，
首次立刻落库，后续只计数，由定时任务（默认 15 秒）把次数回写 `detail`。

```bash
# 查最近的越权尝试
curl -s -H "Authorization: Bearer $TOKEN" \
  "localhost:8080/api/v1/audit-logs?action=ACCESS_DENIED&size=50" | jq '.data.items[] | {createdAt,actor,objectId,detail}'
```

可配置项（`application.yml` / 环境变量同义）：

| 键 | 默认 | 说明 |
|---|---|---|
| `dataark.audit.denied-enabled` | `true` | 关闭后完全不记录也不占用内存 |
| `dataark.audit.denied-window-seconds` | `60` | 聚合窗口；越小越敏感、写库越多 |
| `dataark.audit.denied-max-keys` | `1000` | 内存中最多跟踪多少个聚合键；超限丢弃并告警 |
| `dataark.audit.denied-flush-interval-seconds` | `15` | 次数回写周期 |

**401 不记录**：没有可信身份，且扫描器/过期 token 数量最大，记下来只会把审计表变成垃圾场。

### 13.4 约束

- **只读**：没有任何修改或删除审计的接口；
- 查询动作**不写**审计（否则结果集会被自己的查询记录污染，见 ADR-0022 决策 4）；
- 保留期清理只能在带外执行：`deploy/scripts/audit-retention.sh`（默认 dry-run）。

## 14. 接口实现状态与后续计划

原第 14 节是一份「后续接口（未实现）」清单，但 T005/T007/T008/T009 交付后清单没有同步，
把 `POST /tasks/{id}/validate`、`POST /runs/{runId}/stop`、`POST /tasks/{id}/reconciliations`
等**早已实现**的接口留在了"未实现"里——B63 收口时删除（保留一条记录，避免有人按旧文档排期）。

**现状**：`docs/openapi/dataark-api-v1.yaml` 声明的每个 path 都有对应控制器实现，
控制器暴露的每个 `/api` 映射也都在契约里，两者由 `OpenApiContractTest` 双向校验。

新增接口的流程：

1. 先写后端实现与测试；
2. 同步更新本文件（调用约定、错误语义、已知限制）与 OpenAPI（path/参数/schema）；
3. 跑 `mvn -f backend/pom.xml -pl dataark-server -am -Dtest=OpenApiContractTest test`；
4. 涉及不可逆或破坏性语义的，在 `docs/ADR/` 记一条决策。

**尚未实现的能力**（不在契约内，避免"画饼"）：任务列表分页（B08 遗留）、
多余键修复（B29）、队列优先级（需产品语义）、多实例共享会话（B37）。
