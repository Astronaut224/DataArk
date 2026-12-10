# SSO 免登（P0 + P0b）实施任务拆分

- 状态：**待执行**
- 日期：2026-12-09
- 上游方案：[docs/SSO-INTEGRATION-PLAN.md](SSO-INTEGRATION-PLAN.md)（决策与证据在那边，本文只讲「怎么改」）
- 范围：**P0（免登链路 + 白名单）+ P0b（用户管理最小闭环）一轮交付**
- 不含：SSO 参数界面化（P1）、外部主体绑定（P1+）、标准 OIDC（不做）

---

## 0. 完成定义（DoD）

一条都不许省：

| # | 出口条件 | 证据形态 |
|---|---|---|
| D1 | 假 IdP 桩下，从「未知用户点入口」到「落进总览页」全链路通 | `tests/auth-smoke/run.sh` 新增断言 PASS |
| D2 | 本地已有账号**未放行**时，SSO 登录返回 403 且留审计 | `SsoApiTest` 用例 + 冒烟用例 |
| D3 | 自动建号只能建 `VIEWER`，且 `source=sso` | 接口测试断言响应与库内记录 |
| D4 | 管理员能在页面上建号、改角色、启停、勾选放行、重置密码 | 前端组件测试 + 浏览器手测截图 |
| D5 | **最后一个可用 ADMIN 不能被停用/降级** | `AuthApiTest` 用例（409） |
| D6 | 票据无效/上游不可达/限流/未配置，错误码与文案符合 §3 契约 | `SsoApiTest` 四类用例 |
| D7 | `OpenApiContractTest` 双向零漂移，且新公开接口有 `security: []` | `mvn -pl dataark-server -am -Dtest=OpenApiContractTest test` 输出 |
| D8 | 三门禁实跑通过并贴真实输出 | `mvn verify` / `pnpm typecheck + test + build` / `auth-smoke` |
| D9 | 文档六件套齐（ADR-0058、ADR-0020 更新、PRD §6.35、API.md、OpenAPI、RUNBOOK、PROGRESS） | 文件存在 + 门禁脚本 |

---

## 1. 变更文件总览

### 1.1 后端（`backend/dataark-server/`）

| 动作 | 文件 | 改动要点 |
|---|---|---|
| **新增** | `src/main/resources/db/migration/V033__sso_login.sql` | `sync_user` 加 `sso_login_allowed`、`source` |
| **新增** | `.../server/auth/sso/SsoProperties.java` | `@ConfigurationProperties("dataark.sso")` |
| **新增** | `.../server/auth/sso/ExternalIdentity.java` | record：`username`、`rawClaims` |
| **新增** | `.../server/auth/sso/ZnwsTicketVerifier.java` | 出站 POST + 整请求 5s + 状态码映射 |
| **新增** | `.../server/auth/sso/SsoLoginService.java` | 白名单校验 → 找/建账号 → 签会话 → 审计 |
| **新增** | `.../server/auth/sso/SsoRateLimiter.java` | 全局令牌桶 + 在飞信号量 |
| **新增** | `.../auth/dto/SsoExchangeRequest.java` | `{ticket}` |
| **新增** | `.../auth/dto/SsoLoginResult.java` | `token/expiresAt/user/landingPath` |
| **新增** | `.../auth/dto/UpdateUserRequest.java` | 可空字段的 PATCH 语义 |
| **新增** | `.../auth/dto/ResetPasswordRequest.java` | `{newPassword}` |
| 修改 | `.../common/api/ErrorCodes.java` | 新增 10 个 SSO/USER 错误码（§3.3） |
| 修改 | `.../auth/AuthUser.java` | record 增 `ssoLoginAllowed`、`source`；`UserView` 同步（**3 处构造点**） |
| 修改 | `.../auth/UserRepository.java` | `SELECT_BASE`/`map`/`insert` 加列；新增 3 个更新方法 |
| 修改 | `.../auth/AuthService.java` | `loginBySso`、`updateUser`、`resetPassword`、最后一个 ADMIN 护栏 |
| 修改 | `.../auth/AuthController.java` | `POST /sso/exchange`、`PATCH /users/{id}`、`POST /users/{id}/password` |
| 修改 | `.../auth/AuthFilter.java` | `PUBLIC_PATHS`（:38-40）加**精确路径** `/api/v1/auth/sso/exchange` |
| 修改 | `.../auth/AdminBootstrap.java` | :80 构造点补 `ssoLoginAllowed=false, source="password"` |
| 修改 | `.../config/PropertiesConfig.java` | `@EnableConfigurationProperties` 里登记 `SsoProperties`（本仓库的集中登记点） |
| 修改 | `src/main/resources/application.yml` | 新增 `dataark.sso` 段（§4.3） |

### 1.2 前端（`frontend/src/`）

| 动作 | 文件 | 改动要点 |
|---|---|---|
| **新增** | `views/SsoLandingView.vue` | 清 URL → 换票 → 落 token → 跳转 |
| **新增** | `views/UserManagementView.vue` | 用户列表 + 新建/改角色/启停/放行/重置密码 |
| 修改 | `types/auth.ts` | `AuthUser` 加 `ssoLoginAllowed?`、`source?`；新增 `SsoLoginResult` |
| 修改 | `api/auth.ts` | `exchangeSsoTicket`、`updateUser`、`resetUserPassword` |
| 修改 | `api/http.ts` | :45 的 401 豁免改成公开接口清单 |
| 修改 | `composables/useAuth.ts` | 新增 `loginWithSsoTicket(ticket)` |
| 修改 | `router/index.ts` | `/sso/landing`（`public`）、`/ops/users`（`adminOnly`） |
| 修改 | `components/OpsTabs.vue` | `tabs` 数组加「用户管理」（仅 ADMIN 可见） |

### 1.3 测试与脚本

| 动作 | 文件 | 说明 |
|---|---|---|
| **新增** | `src/test/java/com/dataark/server/auth/SsoApiTest.java` | 假 IdP = `com.sun.net.httpserver.HttpServer` |
| 修改 | `src/test/java/com/dataark/server/auth/AuthApiTest.java` | 加用户管理用例（含最后一个 ADMIN 护栏） |
| **新增** | `frontend/tests/sso-landing.spec.ts` | 落地页换票与清理 URL |
| **新增** | `frontend/tests/user-management.spec.ts` | 列表与操作 |
| 修改 | `frontend/tests/auth-interceptor.spec.ts` | 断言 exchange 的 401 不触发全局登出 |
| 修改 | `frontend/tests/use-auth.spec.ts` | `loginWithSsoTicket` |
| 修改 | `frontend/tests/router-v030.spec.ts` | 新路由与 `adminOnly` |
| **新增** | `tests/auth-smoke/fake-idp.py` | 冒烟用假 IdP |
| 修改 | `tests/auth-smoke/run.sh` | 启动假 IdP + 免登断言（含审计表断言） |

---

## 2. 任务序列

> 依赖顺序：T1 → T2 → T3 → T4 → T5 →（T7/T8 可并行）→ T6 → T9 → T10 → T11 → T12。
> 每个任务结束都要能编译 + 跑通本任务的测试，不留半成品。

### T1 数据与模型层（0.5 人日）

**目标**：`sync_user` 能表达「是否允许统一登录」与「账号来源」。

1. **新增 `V033__sso_login.sql`**：

```sql
-- 统一登录（SSO）：允许某账号使用免登进入；来源用于区分"人建的"与"SSO 自动建的"
ALTER TABLE sync_user ADD COLUMN sso_login_allowed INTEGER NOT NULL DEFAULT 0;
ALTER TABLE sync_user ADD COLUMN source TEXT NOT NULL DEFAULT 'password';
CREATE INDEX idx_sync_user_source ON sync_user(source);
```

> 存量行自动获得 `sso_login_allowed=0`、`source='password'`——**这正是要的**：
> 升级后既有账号（含 `admin`）**一律不能免登**，必须管理员显式放行。

2. **`AuthUser.java`**：record 加两个分量（放在 `lastLoginAt` 之后，保持可读）：

```java
boolean ssoLoginAllowed,
String source,          // "password" | "sso"
```

`UserView` 同步加这两个字段（**增量字段，前端不改也不会崩**）。

3. **`UserRepository.java`**：
   - `SELECT_BASE` 的列清单加 `sso_login_allowed, source`；
   - `map()` 里 `rs.getInt("sso_login_allowed") == 1`、`rs.getString("source")`；
   - `insert()` 加两列与两个占位符；
   - 新增：

```java
public void updateProfile(String id, String displayName, String role, boolean enabled,
                          boolean ssoLoginAllowed, Instant now) { ... }
public long countOtherEnabledAdmins(String excludeId) { ... }   // "最后一个 ADMIN" 护栏用
```

> 密码写入**复用现有** `UserRepository.updatePassword(id, hash, now)`（:71），不要新增重载。
> 注意它不会清 `failed_attempts`——重置密码时应一并清零（参照 `updatePassword` 里已有的 SQL 写法）。

4. **`AdminBootstrap.java:80`**、**`AuthService.java:157`** 两处构造点补 `false, "password"`(建号时可传 `"sso"`)。

**验收**：`mvn -pl dataark-server -am -DskipTests compile` 通过；`AuthApiTest` 原有 13 例仍全绿（证明加列没破坏登录）。

---

### T2 配置与出站验票（0.5 人日）

**新增 `sso/SsoProperties.java`**：

```java
@ConfigurationProperties("dataark.sso")
public record SsoProperties(
        boolean enabled,            // 默认 false —— 功能总开关
        String verifyUrl,
        String sharedSecret,
        boolean autoProvision,      // 默认 true —— 否则新人进不来（方案 §6.2）
        String defaultLandingPath,  // 默认 /overview
        String issuer,              // 默认 znws
        int rateLimitPerMinute,     // 默认 300（稳态）
        int rateLimitBurst,         // 默认 50（突发）
        int maxInflight) { ... }    // 默认 8（在飞上限）
```

> 限流参数用**扁平字段**而非嵌套 record：`@ConfigurationProperties` 的 record 嵌套需要额外绑定，
> 这里没有分组的必要；扁平写法 `DATAARK_SSO_RATE_LIMIT_PER_MINUTE` 之类的环境变量也更好记。
>
> **登记方式**：本仓库不把 `@EnableConfigurationProperties` 散在各组件上，而是集中在
> `config/PropertiesConfig.java`（:13-15）——把 `SsoProperties.class` 加进那个注解即可，不要新起一个 `@Configuration`。

**新增 `sso/ZnwsTicketVerifier.java`**（照 `backfill/load/HttpDorisStreamLoadClient.java` 的写法）：

| 要点 | 做法 |
|---|---|
| 客户端 | `HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))`，**不跟随重定向** |
| 超时 | `HttpRequest.newBuilder(...).timeout(Duration.ofSeconds(5))` ← **整请求截止**（不是仅连接） |
| 请求 | `POST <verifyUrl>`，`Authorization: Bearer <psk>`，`Content-Type: application/json`，body `{"ticket":"..."}` |
| 200 | 解析 `{"claims":{...}}`；`claims.username` 非空字符串，否则 `502` |
| 401 | `401 SSO_TICKET_INVALID` |
| 其它非 2xx | `502 SSO_UPSTREAM_UNAVAILABLE` |
| 网络异常/超时 | `502 SSO_UPSTREAM_UNAVAILABLE`（**不重试**：票据单次，重试无意义且放大） |
| 日志 | 只打 `ticket` 前 8 位 + HTTP 状态；**绝不打 PSK、完整 ticket** |

**落地页归一化**（放本类或 `SsoLoginService`，二选一，别两处都写）：

```java
static String normalizeLanding(String raw, String fallback) {
    if (raw == null || raw.isBlank()) return fallback;
    if (!raw.startsWith("/") || raw.startsWith("//")) return fallback;
    if (raw.contains("..") || raw.contains("://")) return fallback;
    if (raw.matches(".*[\\r\\n\\t\\\\].*")) return fallback;
    return raw;
}
```

**验收**：单元测试覆盖 200/401/500/超时/无 claims 五种分支（可用 `HttpServer` 直接起在本机随机端口）。

---

### T3 账号映射与会话（0.5 人日）——**本方案的安全核心**

**新增 `sso/SsoLoginService.java`**，主流程（顺序不能乱）：

```
1. 未配置（enabled=false 或 verifyUrl/psk 为空） → 503 SSO_DISABLED
2. 限流检查（T4）                              → 429 SSO_RATE_LIMITED
3. verifier.verify(ticket)                     → 401/502 按 §3
4. username = claims.username.trim()，转小写（Locale.ROOT）
5. 本地查账号 findByUsername(lower)
   ├─ 命中 且 !enabled            → 403 SSO_USER_DISABLED
   ├─ 命中 且 !ssoLoginAllowed    → 403 SSO_LOGIN_NOT_ALLOWED     ← 白名单，最重要的一条
   ├─ 命中 且 已放行              → 直接用（角色按库里原样）
   └─ 未命中
        ├─ config.autoProvision=false → 403 SSO_USER_NOT_PROVISIONED
        └─ true → 建号：role=VIEWER、source="sso"、ssoLoginAllowed=true、
                    passwordHash=BCrypt(随机 24 字节，丢弃)、校验失败见下
6. sessionStore.create(user) → token（复用现有会话，TTL 12h 不变）
7. landingPath = normalizeLanding(claims.landing_path, config.defaultLandingPath)
8. 审计 SSO_LOGIN_SUCCESS；返回 SsoLoginResult
```

**三个必须显式处理的细节**：

| 细节 | 做法 | 为什么 |
|---|---|---|
| 用户名格式 | 复用 `AuthService.validateUsername`（保留字）+ 自身格式校验 `^[a-z0-9_.-]{2,32}$` | `validateUsername` 抛的是 **400**，SSO 路径要捕获后转 **403 `SSO_USERNAME_INVALID`**，否则前端拿到 400 会以为是请求格式错 |
| 建号撞唯一索引 | 捕获 `DuplicateKeyException` 后**重查一次** `findByUsername`：查到就按"已存在"继续（并发首登的幂等）；查不到才 403 `SSO_USERNAME_CONFLICT` | `ux_sync_user_username` 是二进制精确索引，两个人同一瞬间首登会撞；直接报错会让其中一个用户莫名失败 |
| 审计归属 | 成功/失败都用被认证的用户名（脱敏）或 `ANONYMOUS`，**绝不用 `SYSTEM`**；成功后必须 `ActorContext.runAs(...)` 再写审计 | exchange 走的是公开白名单，过滤器给的是 `ANONYMOUS`；不显式 `runAs` 的话"谁登录了"在审计里查不到（`AuthService.login` 的 `recordAs` 就是同一处理） |

> 失败审计必须由本服务自己写：全局 `DeniedAccessAuditFilter` 对**无会话的 403 故意不记录**
> （见 `DeniedAccessAuditFilter.recordIfDenied`），而 exchange 是公开接口。

**信号量必须 try/finally**：

```java
if (!rateLimiter.tryAcquire()) throw new ApiException(TOO_MANY_REQUESTS, SSO_RATE_LIMITED, ...);
try {
    return doExchange(ticket);      // 任何异常都要能走到 finally
} finally {
    rateLimiter.release();          // 漏一次 release，许可会被永久吃掉，最终所有登录 429
}
```

**验收**：`SsoApiTest` 用例见 §5.1-A。

---

### T4 限流（0.25 人日）

**新增 `sso/SsoRateLimiter.java`**：**全局令牌桶 + 在飞信号量**，不用 per-IP。

```java
boolean tryAcquire();   // 令牌桶：稳态 config.rateLimitPerMinute（默认 300），突发 config.rateLimitBurst（默认 50）
void release();         // Semaphore(config.maxInflight)（默认 8）：在飞请求上限
```

理由（照方案 S2）：同源反代下 `getRemoteAddr()` 恒为反代 IP（仓库**未配置** `forward-headers-strategy`），
`X-Forwarded-For` 又是 `$proxy_add_x_forwarded_for`（可伪造）——per-IP 限流要么误伤全员、要么形同虚设。
全局桶挡住脚本刷，信号量保证 `8 × 5s` 最多占 8 个线程。

**验收**：连打 N+1 次（N=突发值）第 N+1 次返回 `429 SSO_RATE_LIMITED`；并发 20 时无 500。

---

### T5 接口接入（0.25 人日）

**`AuthController.java`** 增：

```java
@PostMapping("/sso/exchange")
public ApiResponse<SsoLoginResult> exchangeSso(@Valid @RequestBody SsoExchangeRequest req) { ... }
```

**`AuthFilter.java:38-40`**：`PUBLIC_PATHS` 加一条**精确路径**：

```java
private static final List<String> PUBLIC_PATHS = List.of(
        "/api/v1/health",
        "/api/v1/auth/login",
        "/api/v1/auth/sso/exchange");   // ← 只加这一条精确路径
```

> **不要**放行 `/api/v1/auth/sso` 整个前缀：同前缀下还有管理接口，`isPublic` 是前缀匹配
> （`equals(prefix) || startsWith(prefix + "/")`，`AuthFilter.java:119-126`）。

**`ErrorCodes.java`** 增（§3.3）。

**OpenAPI + API.md**：新 path 必须写 `security: []`（契约有全局 `security`，见 `dataark-api-v1.yaml:67-72`），
并改那行"除 health 与 auth/login 外都要求登录"的注释。

**验收**：`OpenApiContractTest` 绿；无 token 调 exchange 得到业务错误而不是 401。

---

### T6 用户管理后端（0.5 人日）

**`AuthController.java`** 增两个 ADMIN-only 接口（复用现有 `requireAdmin(session)`）：

```java
@PatchMapping("/users/{id}")            // {displayName?, role?, enabled?, ssoLoginAllowed?}
@PostMapping("/users/{id}/password")    // {newPassword}
```

**`AuthService.java`** 增：

```java
public AuthUser.UserView updateUser(String id, UpdateUserRequest patch, SessionStore.Session actor)
public void resetPassword(String id, String newPassword, SessionStore.Session actor)
```

**三条护栏（缺一不可）**：

| 护栏 | 规则 | 错误 |
|---|---|---|
| 锁不死 | 若把某 ADMIN 停用或降级，且 `countOtherEnabledAdmins(id) == 0` → 拒绝 | `409 LAST_ADMIN_PROTECTED`「不能停用或降级最后一个可用的管理员」 |
| 密码强度 | 重置密码复用 `AuthService.validatePasswordStrength` | `400`（与改密一致） |
| 会话清理 | 停用账号或重置密码后，`sessionStore.revokeAllOf(userId)` | 被停用的人立刻掉线，而不是等 TTL |

**审计动作**（各一条，detail 带 before→after）：
`USER_ROLE_CHANGED` / `USER_ENABLED_CHANGED` / `SSO_LOGIN_ALLOWED_CHANGED` / `USER_PASSWORD_RESET`。

**验收**：`AuthApiTest` 新增用例（§5.1-B），原有 13 例不回退。

---

### T7 前端登录态与拦截器（0.25 人日）

1. **`types/auth.ts`**：`AuthUser` 加 `ssoLoginAllowed?: boolean`、`source?: string`；新增

```ts
export interface SsoLoginResult extends LoginResult { landingPath: string }
```

2. **`api/auth.ts`**：

```ts
export function exchangeSsoTicket(ticket: string): Promise<SsoLoginResult> {
  return unwrap(http.post<ApiEnvelope<SsoLoginResult>>(`${BASE}/sso/exchange`, { ticket }))
}
export function updateUser(id: string, payload: {...}): Promise<AuthUser> { ... }
export function resetUserPassword(id: string, newPassword: string): Promise<void> { ... }
```

3. **`api/http.ts:45`**——**必须改**，否则票据失效会把已登录会话清掉：

```ts
// 登录类接口的 401 是"凭据不对"，不是"掉登录态"，不能触发全局登出
const PUBLIC_AUTH_CALLS = ['/auth/login', '/auth/sso/exchange']
if (!PUBLIC_AUTH_CALLS.some((path) => url.includes(path))) { clearAuth(); onUnauthorized?.() }
```

4. **`composables/useAuth.ts`** 增：

```ts
async function loginWithSsoTicket(ticket: string) {
  const result = await exchangeSsoTicket(ticket)
  persist(result.token, result.user)
  return result            // 调用方拿 result.landingPath
}
```

**验收**：`auth-interceptor.spec.ts` 新用例「exchange 的 401 不清 token、不跳转」；`use-auth.spec.ts` 新用例。

---

### T8 前端落地页（0.25 人日）

**新增 `views/SsoLandingView.vue`** + 路由：

```ts
{ path: '/sso/landing', name: 'sso-landing',
  component: () => import('@/views/SsoLandingView.vue'),
  meta: { title: '统一登录', public: true } },
```

组件逻辑（**顺序是安全要求**）：

```ts
const exchanging = ref(false)
let started = false                       // 模块级守卫，防路由重入重复消费
onMounted(async () => {
  if (started) return
  started = true
  const ticket = String(route.query.ticket ?? '')
  // ① 先清 URL：票据是一次性的，不该留在地址栏/历史里。
  //    用 router.replace 而不是硬编码路径——写死 '/sso/landing' 在非根 base 部署下会跳错地方
  await router.replace({ name: 'sso-landing', query: {} })
  if (!ticket) { error.value = '缺少登录票据，请从 znws 重新进入'; return }
  try {
    const result = await auth.loginWithSsoTicket(ticket)
    await router.replace(result.landingPath || '/overview')   // ② 只信后端给的落地页
  } catch (cause) {
    error.value = errorMessage(cause)     // ③ 失败不重试（票据单次）
  }
})
```

模板：loading 态 / 错误态（提示 + 「去登录页」按钮 `/login`）两种即可。

> **不要**用 `route.query.redirect` 之类的前端参数决定跳转目标——落地页只认后端返回的 `landingPath`，
> 否则就是开放重定向。

**验收**：`sso-landing.spec.ts` 见 §5.2。

---

### T9 前端用户管理页（0.5 人日）

**新增 `views/UserManagementView.vue`** + 路由 + 页签：

```ts
{ path: '/ops/users', name: 'ops-users',
  component: () => import('@/views/UserManagementView.vue'),
  meta: { title: '用户管理', adminOnly: true } },
```

`OpsTabs.vue` 的 `tabs` 数组加（沿用现有 admin 条件展开的写法）：

```ts
...(isAdmin.value ? [{ name: 'ops-users', label: '用户管理' }] : []),
```

> `UserManagementView.vue` 的模板顶部要渲染 `<OpsTabs />`——现有四个 `/ops/*` 页面
> （`OpsEnvironmentView` / `OpsLogsView` / `OpsRecoveryView` / `AuditLogView`）都这么做，漏了就不成体系。

页面内容：

| 区块 | 字段/操作 |
|---|---|
| 列表 | 用户名、显示名、角色（下拉可改）、启用（开关）、**来源**（密码/SSO，只读标签）、**允许统一登录**（开关）、最近登录 |
| 行内 | 改角色、启停、勾放行、重置密码（弹窗输入）、保存 |
| 顶部 | 「新建用户」弹窗：用户名、显示名、初始密码、角色 |
| 护栏提示 | 尝试停用/降级最后一个 ADMIN 时，把后端 409 的文案**原样展示**（不要自己造一句） |
| 空态 | 「还没有其他账号。可以从这里新建，或开启统一登录让 SSO 自动建只读账号」 |

**验收**：`user-management.spec.ts` + 浏览器手测（D4）。

---

### T10 契约与文档（0.5 人日）

| 文件 | 内容 |
|---|---|
| `docs/openapi/dataark-api-v1.yaml` | 3 条新 path（`sso/exchange` 带 `security: []`；`users/{id}`、`users/{id}/password`）+ 全局注释更正 |
| `docs/API.md` | §auth 表格补 3 行；补错误码说明 |
| `docs/PRD.md` | 新增 §6.35「SSO 免登与用户管理验收」（Q1–Q12）；§6.16 Q2 的白名单范围扩写 |
| `docs/ADR/ADR-0058-sso-ticket-integration.md` | 新写：选方案 A 的理由、不做 OIDC 的理由、白名单模型、自动建号默认开的取舍、5s/限流参数依据 |
| **`docs/ADR/ADR-0020-authentication.md`** | **必须更新**：决策三的公开白名单现在是 3 条（health / login / sso·exchange），并加交叉引用 |
| `docs/RUNBOOK.md` | 对接五步（身份源注册→复制验票地址/PSK→配环境变量→验证→放行账号）、PSK 轮换、内网明文风险、故障排查表 |
| `docs/DEVELOPMENT-PROGRESS.md` | 里程碑行 + 附录 A 新编号（**B70 起**）+ 门禁证据 + 未验证项（U1/U4/U5） |

---

### T11 冒烟桩（0.5 人日）

**新增 `tests/auth-smoke/fake-idp.py`**（python3 标准库，无第三方依赖）：

```
POST /api/sso/verify
  Authorization: Bearer <psk>   不匹配 → 401
  ticket = "good-<name>"        → 200 {"claims":{"username":"<name>","landing_path":"/overview"}}
  ticket = "bad"                → 401 {"detail":"invalid or expired ticket"}
  ticket = "slow"               → sleep 8s（验证我方 5s 超时 → 502）
```

**`tests/auth-smoke/run.sh`** 新增（在现有 30 项断言后追加）：

| 断言 | 期望 |
|---|---|
| 未配置 SSO 时调 exchange | `503` + `SSO_DISABLED` |
| 用 `good-zhangsan` 换取 token | `200`，返回 token，且 `GET /auth/me` 得到 `zhangsan` |
| 该账号角色 | `viewer`（自动建号只能是只读） |
| 该账号 `source` | `sso` |
| 用伪造 ticket | `401 SSO_TICKET_INVALID` |
| `slow` ticket | `502 SSO_UPSTREAM_UNAVAILABLE`（且耗时 < 8s） |
| 本地 `smoke-admin` 用 SSO 进入 | `403 SSO_LOGIN_NOT_ALLOWED`（**白名单生效的铁证**） |
| 管理员放行 `smoke-admin` 后再试 | `200`，且角色仍为 `admin` |
| 审计表 | 存在 `SSO_LOGIN_SUCCESS` 与 `SSO_LOGIN_FAILED`；detail 不含完整 ticket |
| 停用该账号后再试 | `403 SSO_USER_DISABLED` |

启动方式（脚本里）：

```bash
"$PY" "$ROOT_DIR/tests/auth-smoke/fake-idp.py" --port "$IDP_PORT" &
IDP_PID=$!
# 平台启动参数追加：
--dataark.sso.enabled=true \
--dataark.sso.verify-url="http://127.0.0.1:$IDP_PORT/api/sso/verify" \
--dataark.sso.shared-secret="$(python -c 'import secrets;print(secrets.token_hex(24))')" \
--dataark.sso.auto-provision=true
```

> 注意：假 IdP 的端口要留出「先以**未配置**启动跑 503 用例、再重启带配置跑其余用例」的编排，
> 或在同一进程用 `--dataark.sso.enabled=false` 起第一个实例、第二个实例开 SSO。**建议后者**（两个端口，互不干扰）。

---

### T12 门禁与证据（0.25 人日）

```bash
mvn -f backend/pom.xml -B clean verify
cd frontend && pnpm typecheck && pnpm test && pnpm build
bash tests/auth-smoke/run.sh
bash tests/ci/check-repo-completeness.sh
mvn -f backend/pom.xml -pl dataark-server -am -Dtest=OpenApiContractTest test
```

全部输出贴进 `docs/DEVELOPMENT-PROGRESS.md` §4 的表格（**真实数字**，不许写"应通过"）。

---

## 3. 接口契约

### 3.1 `POST /api/v1/auth/sso/exchange`（公开）

```jsonc
// 请求
{ "ticket": "kB3x..." }
// 200
{ "code": "OK", "traceId": "…", "data": {
    "token": "…", "expiresAt": "2026-12-10T04:00:00Z",
    "user": { "id":"usr_…","username":"zhangsan","displayName":"zhangsan",
              "role":"VIEWER","enabled":true,"lastLoginAt":null,
              "ssoLoginAllowed":true,"source":"sso" },
    "landingPath": "/overview" } }
```

### 3.2 `PATCH /api/v1/auth/users/{id}`（ADMIN）

```jsonc
{ "displayName": "张三", "role": "OPERATOR", "enabled": true, "ssoLoginAllowed": false }
// 字段全部可空：只提交要改的；返回更新后的 UserView
```

`POST /api/v1/auth/users/{id}/password`：`{"newPassword":"…"}` → `200`（并踢掉该用户全部会话）。

### 3.3 错误码

| 码 | HTTP | 场景 |
|---|---|---|
| `SSO_DISABLED` | 503 | 未启用/未配置完整 |
| `SSO_TICKET_MISSING` | 400 | 缺 ticket |
| `SSO_TICKET_INVALID` | 401 | 票据无效/过期/已用 |
| `SSO_UPSTREAM_UNAVAILABLE` | 502 | 上游不可达/异常/超时 |
| `SSO_RATE_LIMITED` | 429 | 触发限流 |
| `SSO_USER_NOT_PROVISIONED` | 403 | 无本地账号且未开自动建号 |
| `SSO_USER_DISABLED` | 403 | 本地账号已停用 |
| `SSO_LOGIN_NOT_ALLOWED` | 403 | **白名单未放行** |
| `SSO_USERNAME_INVALID` | 403 | 用户名格式/保留字不合法 |
| `SSO_USERNAME_CONFLICT` | 403 | 建号撞唯一索引 |
| `LAST_ADMIN_PROTECTED` | 409 | 停用/降级最后一个可用 ADMIN |
| `USER_NOT_FOUND` | 404 | 用户管理目标不存在 |

---

## 4. 配置

### 4.1 环境变量

| 变量 | 默认 | 说明 |
|---|---|---|
| `DATAARK_SSO_ENABLED` | `false` | 总开关（fail-closed） |
| `DATAARK_SSO_VERIFY_URL` | 空 | `http://<idp>/api/sso/verify` |
| `DATAARK_SSO_SHARED_SECRET` | 空 | 身份源「接入信息」里的共享密钥 |
| `DATAARK_SSO_AUTO_PROVISION` | `true` | 自动建只读账号 |
| `DATAARK_SSO_DEFAULT_LANDING_PATH` | `/overview` | 站内相对路径 |
| `DATAARK_SSO_ISSUER` | `znws` | 审计/日志标识 |
| `DATAARK_SSO_RATE_LIMIT_PER_MINUTE` | `300` | 全局令牌桶稳态速率 |
| `DATAARK_SSO_RATE_LIMIT_BURST` | `50` | 允许的突发量 |
| `DATAARK_SSO_MAX_INFLIGHT` | `8` | 同时在飞的验票请求上限（`8 × 5s` 最多占 8 线程） |

### 4.2 `application.yml` 追加

```yaml
dataark:
  sso:
    enabled: ${DATAARK_SSO_ENABLED:false}
    verify-url: ${DATAARK_SSO_VERIFY_URL:}
    shared-secret: ${DATAARK_SSO_SHARED_SECRET:}
    auto-provision: ${DATAARK_SSO_AUTO_PROVISION:true}
    default-landing-path: ${DATAARK_SSO_DEFAULT_LANDING_PATH:/overview}
    issuer: ${DATAARK_SSO_ISSUER:znws}
    rate-limit-per-minute: ${DATAARK_SSO_RATE_LIMIT_PER_MINUTE:300}
    rate-limit-burst: ${DATAARK_SSO_RATE_LIMIT_BURST:50}
    max-inflight: ${DATAARK_SSO_MAX_INFLIGHT:8}
```

> 部署侧同步 `.env.example`（占位符）与 compose 透传；**不得出现真实地址/密钥**。

---

## 5. 测试清单

### 5.1 后端

**A. `SsoApiTest`（新增）** —— 假 IdP 用 `com.sun.net.httpserver.HttpServer` + `@DynamicPropertySource`：

| # | 用例 | 断言 |
|---|---|---|
| A1 | 未知用户 + 自动建号开 | 200；`user.role=VIEWER`；`user.source=sso`；`ssoLoginAllowed=true`；`GET /auth/me` 可用 |
| A2 | 未知用户 + 自动建号关 | 403 `SSO_USER_NOT_PROVISIONED` |
| A3 | 已有账号未放行（`admin` 自己） | 403 `SSO_LOGIN_NOT_ALLOWED` + 审计一条 |
| A4 | 已有账号已放行（置 `sso_login_allowed=1`） | 200；角色沿用库里原值 |
| A5 | IdP 返回大驼峰 `Admin`，本地 `admin` 未放行 | 403（**不得**落到 ADMIN） |
| A6 | 已停用账号 | 403 `SSO_USER_DISABLED` |
| A7 | 票据无效（IdP 回 401） | 401 `SSO_TICKET_INVALID` |
| A8 | IdP 回 500 | 502 `SSO_UPSTREAM_UNAVAILABLE` |
| A9 | IdP 慢响应 6s | 502，且响应耗时 < 8s（前端 8s 超时内） |
| A10 | 未配置 SSO | 503 `SSO_DISABLED` |
| A11 | 缺 ticket | 400 `SSO_TICKET_MISSING` |
| A12 | 落地页 `https://evil` / `//evil` / `/a/../b` | 均回落 `/overview` |
| A13 | 保留字用户名 `system` / `anonymous` | 403 `SSO_USERNAME_INVALID` |
| A14 | 大小写：`ZhangSan` 与 `zhangsan` | 不重复建号，返回同一 `id` |
| A15 | 限流：突发 +1 | 第 N+1 次 429 `SSO_RATE_LIMITED` |
| A16 | 审计不含敏感 | 库内 detail 不含完整 ticket/PSK；成功/失败各一条 |

**B. `AuthApiTest`（扩充）**：

| # | 用例 | 断言 |
|---|---|---|
| B1 | 新建用户后 `source=password`、`ssoLoginAllowed=false` | 响应断言 |
| B2 | ADMIN 改他人角色 | 200 + `USER_ROLE_CHANGED` 审计 |
| B3 | ADMIN 停用他人 | 200 + 该用户已有 token 立即 401 |
| B4 | **停用自己（唯一 ADMIN）** | 409 `LAST_ADMIN_PROTECTED` |
| B5 | **降级自己（唯一 ADMIN）** | 409 |
| B6 | 有第二个 ADMIN 后，可停用原 ADMIN | 200 |
| B7 | 勾选/取消 `ssoLoginAllowed` | 200 + 审计 |
| B8 | 重置他人密码 | 200；该用户旧会话失效 |
| B9 | 重置密码太弱 | 400 |
| B10 | OPERATOR/VIEWER 调用 PATCH | 403 |
| B11 | `/auth/me` 与 `/users` 返回新字段 | 字段存在且类型正确 |

> 鉴权测试类要显式开鉴权：`@SpringBootTest(properties = {"dataark.security.auth-disabled=false", ...})`（照 `AuthApiTest` 现有写法）。

> **A15 的坑**：限流器是单例 Bean，会在同一个测试类的方法之间**共享状态**——A15 打满桶之后，
> 后续用例可能莫名 429。做法：`SsoRateLimiter` 提供包级 `reset()`，在 `@BeforeEach` 里清空；
> 或用 `@DirtiesContext`（重，不推荐）。**这一条不处理，测试会变成顺序相关的不稳定测试。**

### 5.2 前端

| # | 文件 | 用例 |
|---|---|---|
| F1 | `sso-landing.spec.ts` | 有 ticket → 调 exchange → 写 sessionStorage → `router.replace(landingPath)` |
| F2 | 同上 | 无 ticket → 显示「缺少登录票据」，**不**发请求 |
| F3 | 同上 | exchange 失败 → 显示后端文案、**不**写 token、**不**重试 |
| F4 | 同上 | 挂载后 URL 已被 `replaceState` 清理（不含 `ticket=`） |
| F5 | 同上 | 重复挂载只发一次请求（`started` 守卫） |
| F6 | `user-management.spec.ts` | 列表渲染含「来源」「允许统一登录」两列 |
| F7 | 同上 | 勾选放行 → 调 `updateUser` 且 payload 只含改动字段 |
| F8 | 同上 | 后端 409 时原样展示文案 |
| F9 | `auth-interceptor.spec.ts` | `/auth/sso/exchange` 的 401 **不清** token、**不**跳转（与 `/auth/login` 同待遇） |
| F10 | `use-auth.spec.ts` | `loginWithSsoTicket` 正确 persist |
| F11 | `router-v030.spec.ts` | `/sso/landing` 未登录可进；`/ops/users` 非 ADMIN 回落总览 |

### 5.3 冒烟（真实进程）与门禁

见 T11 断言表 + T12 命令清单。

### 5.4 手工验证（D4 的证据）

1. 用 `admin` 密码登录 → 运维中心 → 用户管理 → 新建一个 `test-viewer`（VIEWER）；
2. 勾选某账号「允许统一登录」→ 该账号能从身份源免登进入，角色正确；
3. 尝试停用自己 → 看到 409 文案；
4. 浏览器从身份源点入口 → 地址栏 `ticket` 参数在页面加载后**消失**，落进总览页。

---

## 6. 依赖与并行

```
T1 ─┬─> T2 ─> T3 ─> T4 ─> T5 ─┬─> T7 ─> T8 ──┐
    └────────────────> T6 ────┴─> T9 ────────┴─> T11 ─> T12
                                                 ▲
                                    T10（文档）可与 T6~T9 并行
```

- **T7/T8（前端免登）** 只依赖 T5 的契约，可与 T6/T9（用户管理）**并行**，适合两人分头做；
- T10 文档可在接口定稿后随时写，不必等前端；
- T11 冒烟要等 T5+T6 都可运行；
- **T12 必须最后**，否则证据里缺用例。

---

## 7. 提交粒度建议（便于回滚与评审）

| # | 提交 | 可独立回滚 |
|---|---|---|
| 1 | `feat(auth): sync_user 增加 SSO 放行标记与来源` | ✅（只加列 + 模型） |
| 2 | `feat(sso): 票据验签客户端与配置` | ✅ |
| 3 | `feat(sso): 免登换票接口（白名单放行 + 自动建只读）` | ✅（含限流） |
| 4 | `feat(auth): 用户管理接口（角色/启停/放行/重置密码）` | ✅ |
| 5 | `feat(web): 统一登录落地页与用户管理页` | ✅（前端可先不发） |
| 6 | `test(sso): 假 IdP 桩与冒烟断言` | ✅ |
| 7 | `docs(sso): ADR-0058 / ADR-0020 更新 / PRD 6.35 / RUNBOOK` | ✅ |

> 上线顺序约束：**先发后端、再发前端**。前端先上会请求不存在的接口（用户管理页 404），
> 但免登落地页在前端先上的情况下会 404 换票接口——所以顺序不能反。

---

## 8. 风险与回滚

| 风险 | 触发信号 | 回滚动作 |
|---|---|---|
| 身份源协议与假设不符（U1/U4/U5） | 联调时 claims 缺 `username` 或票据换不到 | 关 `DATAARK_SSO_ENABLED`，功能整体停用，本地登录不受影响 |
| 误放行特权账号 | 审计里出现 `SSO_LOGIN_SUCCESS` 但角色为 ADMIN 且非预期 | 取消勾选 `ssoLoginAllowed` + `revokeAllOf`；查 `SSO_LOGIN_ALLOWED_CHANGED` 审计 |
| 限流误伤（早高峰集中登录） | 429 增多 | 调大令牌桶（配置化，无需改码） |
| 迁移出问题 | 启动失败 | 迁移只做 `ADD COLUMN`（有默认值），**可回退**：删列或忽略；SQLite 支持 ADD COLUMN 不影响存量行 |

---

## 9. 本轮明确不做（防范围蔓延）

- ❌ SSO 参数界面化（P1）——先走环境变量；
- ❌ `sso_identity` 外部主体绑定（依赖 U1）；
- ❌ 外部 IdP 抽象层 / OIDC；
- ❌ 单点登出（身份源不支持）；
- ❌ 组/角色映射（claims 里没有）；
- ❌ 用户删除（只做停用：删了 ID 会让审计历史断链）；
- ❌ 按 IP 限流（见 T4 理由）。

---

## 10. 开工前自评（第二轮评审）

评审方式：把清单逐条对回代码，找"写了但落不了地"的地方。共 14 条，**3 条需要改计划**，其余是执行注意。

### 10.1 改了计划的 3 条

| # | 发现 | 处置 |
|---|---|---|
| F1 | **`validateUsername` 是包级私有**（`AuthService.java:197`），新包 `auth.sso` 根本调不到。若为此把它改成 `public`，等于为了新功能放松既有封装 | **调整类职责**：账号映射逻辑放回 `AuthService`（新增 `loginBySso`，同包可复用 `validateUsername`/`encoder`/`userRepository`/`auditLogRepository`）；`SsoLoginService` 只做编排（读配置 → 限流 → 验票 → 调 `AuthService.loginBySso` → 拼落地页）。`auth.sso` 包只剩配置、验票客户端、限流器 |
| F5 | 冒烟脚本里"未配置 → 503"和"已配置 → 正常"**同一个进程验不了**（配置在启动时固定） | **冒烟只覆盖开启路径**；`SSO_DISABLED`(503) 由 `SsoApiTest` A10 覆盖。不在冒烟里为一条断言多起一次进程 |
| F9 | `V033` 给 `source` 建索引没必要：用户表就几十到几百行，查询是"按来源筛选"，全表扫远快于索引维护 | **去掉 `idx_sync_user_source`**，迁移只做两个 `ADD COLUMN` |

### 10.2 执行注意（不改计划）

| # | 注意点 |
|---|---|
| F2 | 契约测试只比 **path 集合**、不校验方法与 `security`。`/v1/auth/users` 已存在，新增的 `PATCH`/`password` 子路径里 `password` 是**新 path** 会被检查，而 `PATCH` 挂在老 path 下**不会变红**——必须人工核对 yaml 里 patch 操作写全 |
| F3 | **环境坑**：PATH 上的 `java` 是 **1.8.0_381**，Maven 走 `JAVA_HOME` 的 21。`tests/*/run.sh` 的兜底是 `JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/java}"` → 若某 shell 没设 `JAVA_HOME`，会用 1.8 跑 Spring Boot 3 直接失败。跑脚本前显式 `export JAVA_HOME=...temurin21` |
| F4 | **pnpm 不在 PATH**，`node` 是 v14。前端命令实际形态：`~/AppData/Roaming/nvm/v22.22.2/node.exe` + `corepack/dist/pnpm.js`（实测 pnpm 11.7.0 可用） |
| F6 | 限流器是单例 Bean，测试间共享状态 → 必须提供 `reset()` 并在 `@BeforeEach` 调用，否则 A15 之后的用例会莫名 429 |
| F7 | `UserView` 加两个字段会同时改变 `/auth/login`、`/auth/me`、`/auth/users` 三个响应；前端 `AuthUser` 用**可选字段**接收，避免打断现有 12 个前端用例 |
| F8 | 自动建号要算一次 BCrypt（~100ms，cost=10）。**只在建号时算**，不要在每次登录都算 |
| F10 | 自动建号的账号必须同时置 `sso_login_allowed=1`——否则"自动建完又被白名单挡住"自相矛盾。A1 要断言这一点 |
| F11 | 落地页归一化只在服务端做一次；前端不二次校验，只信返回值 |
| F12 | `source` 只有 `password`/`sso` 两值，后者不可在界面修改（是事实记录，不是开关） |
| F13 | `PATCH /api/v1/auth/users/{id}` 落在 `selfService` 前缀（`/api/v1/auth/`）内，会被过滤器**豁免**写角色检查、由控制器 `requireAdmin` 拦。安全等价（都是 403），但审计 reason 会从 `ROLE_READ_ONLY` 变成 `FORBIDDEN`——知道即可，不阻塞 |
| F14 | 工作量复核：后端 2.5 + 前端 1.0 + 测试文档 1.25 ≈ 4.75 人日，与清单一致 |

### 10.3 结论

**计划可行，按 F1/F5/F9 微调后开工。** 三个调整都是"让设计贴合既有代码结构"，不是削减功能：
- F1 让复用真实发生（而不是复制一份校验逻辑，或者为它开封装口子）；
- F5 让冒烟专注它唯一不可替代的价值（真实进程 + 真实 HTTP）；
- F9 让迁移面最小化（只加列，可回退）。

开工顺序按 §6 的依赖图：**T1 → T2 → T3 → T4 → T5 → T6**（后端闭环，先让 `mvn verify` 绿），再 T7–T9（前端），最后 T10–T12。
