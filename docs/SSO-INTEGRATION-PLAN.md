# 外部统一登录（znws ticket 模式）分析与接入方案

- 状态：**分析草案（未进入实施）**
- 日期：2026-12-09
- 分析对象：`D:\workspace\zproject\dabiao`（智能打标系统，SSO 收票方）+ `D:\workspace\zproject\znws`（身份源，票据签发方）
- 关联：`docs/ADR/ADR-0020-authentication.md`、`docs/PRD.md` §6.16（B12 验收口径）
- **执行清单**：[docs/SSO-P0-TASKS.md](SSO-P0-TASKS.md)（P0+P0b 的文件级改动与测试清单；本文只讲决策与证据）
- 结论口径：严格遵守 [AGENTS.md](../AGENTS.md)「铁律」，结论分 **已验证 / 未验证 / 推断** 三级
- 脱敏说明：本文所有主机地址、账号、密钥一律以占位符表示（遵守
  [DEVELOPMENT-PROGRESS.md](DEVELOPMENT-PROGRESS.md) §2.3 安全红线：真实 IP 不得写入提交文件）

---

## 0. 结论摘要

1. **功能本质**：这不是标准 SSO（OIDC/SAML/CAS），而是一套**私有「一次性票据 + 服务端凭预共享密钥内省」**协议。
   身份源铸一张短时、单次消费的 ticket，把浏览器 302 到目标系统；目标系统**后端**用 `Bearer <PSK>` 调身份源的
   `POST /api/sso/verify` 换回身份断言（claims），再签自己的本地会话。
2. **通用性**：在「同为该身份源生态的收票方」范围内通用性**好**（收票方实现约 470 行、4 个配置项、不绑定业务域）；
   作为**跨身份源**的通用 SSO **通用性差**（换 IdP 必须重写；无发现机制、无签名断言、无稳定主体标识、
   无组/角色映射、无登出联动）。**不要把「能接 znws」表述成「支持 SSO」。**
3. **能否加入 DataArk**：**可以**，但**不能照抄**。协议与 DataArk 无冲突，冲突全在**本地会话载体**：
   参照实现用 `Set-Cookie` + 302；DataArk 明确「不读 Cookie」、用 `Authorization: Bearer` + sessionStorage（ADR-0020）。
   因此落地方式改为**前端落地路由 + 票据兑换接口**。
4. **照抄会带进两类问题**（参照实现自身也有）：
   - **提权 / 冒名**：其账号映射按**用户名**匹配已有账号并**沿用该账号角色**。而两个系统的用户名是两套命名空间，
     撞名即等于把本地权限交出去。DataArk 里 `OPERATOR` 已能执行「确认修复并删除生产数据」这类操作
     （`RepairController.confirm` 无 ADMIN 校验，只受 `canWrite()` 约束），所以撞库不止威胁 ADMIN。
     **修法：显式放行白名单**——本地账号必须由 ADMIN 勾过「允许统一登录」才认，否则一律拒绝（§6.6.1 有大白话解释）。
   - **可被刷**：其收票路由无速率限制；DataArk 的兑换接口是**公开 XHR**（不是一次性浏览器导航），
     每笔最长占线程数秒，放大风险更高。
5. **工作量**：Java/Node 异构，属**重写而非移植**。**P0（免登可上线）4–6 人日**；
   **+ P0b（用户管理最小闭环，本方案的前提缺口）≈ 2 人日**；若还要带 SSO 设置界面则 **+3–4 人日**。
   依据见 §6.9（对照 engine settings：1417 行仅对应 1 个 GET + 1 个 PUT）。
6. **前置**：P0 **不阻塞**——白名单模型只用 `claims.username`，而这一点已由参照实现实证（它读的就是 `username` 与 `landing_path`）。
   **U1（完整 claims / 稳定主体 id）是 P1 的前置**：它决定主体绑定与角色映射能不能做，不决定 P0 能不能上线。
   U4/U5 同样只影响细节（票据绑定与重试策略），按「保守假设 + 假桩验证」处理即可，并在文档里如实标注**未验证**。

---

## 1. 分析范围与证据

### 1.1 已阅读的源码（一手证据）

| 系统 | 文件 | 作用 |
|---|---|---|
| 参照 | `apps/server/src/znwsSso.ts`（142 行） | 配置解析、URL/落地页归一化、验票 HTTP 客户端 |
| 参照 | `apps/server/src/znwsSsoRoutes.ts`（140 行） | 收票路由：建号、签会话、302 |
| 参照 | `apps/server/src/znwsSsoSettings.ts`（188 行） | 界面配置存储、env/UI 优先级合并 |
| 参照 | `apps/server/src/authService.ts`（diff +79 行） | `ensureSsoUser`（156）、`mintSessionForUser`（201） |
| 参照 | `apps/server/src/server.ts`（diff +28 行） | 路由挂载位置、管理接口 |
| 参照 | `apps/server/src/configStore.ts`（64–69） | 原子写 + `0600` |
| 参照 | `apps/server/test/tree-tagging/znwsSso*.test.ts`（103 + 70 行） | 配置/回调/账号用例 |
| 身份源 | `docs/外部系统SSO免登对接说明.md`（128 行） | **反方向**协议文档（对方后端换 code） |
| 身份源 | `hermes-agent/hermes_cli/dashboard_auth/sso_codes.py`、`web_server.py:14394` | 反方向的 code 存储与 `/api/sso/ticket` |
| DataArk | `auth/*.java`、`security/SecretCipher.java`、`repair/RepairController.java`、`engine/EngineSettingsService.java` | 现有鉴权、加密、写操作面、配置持久化范式 |
| DataArk | `frontend/src/{composables/useAuth.ts,api/http.ts,router/index.ts,views/LoginView.vue}` | 登录态、拦截器、路由守卫 |
| DataArk | `deploy/docker/web/nginx.conf`、`deploy/scripts/backup.sh`、`docs/openapi/dataark-api-v1.yaml` | 部署、备份、契约门禁 |

### 1.2 实测证据（真实实例，地址脱敏）

对身份源测试实例（`<idp-host>:<port>`）做了只读探测，**不涉及任何凭据**：

| 请求 | 结果 | 能证明什么 |
|---|---|---|
| `POST /api/sso/verify`，无 Authorization，`{"ticket":"probe"}` | `401` + `{"detail":"invalid or expired ticket"}` | 端点**存在**；票据无效拒绝；缺 PSK 也拒绝 |
| 同上，`Authorization: Bearer probe` | `401` | 错误 PSK 与无效票据同样被拒（不区分，避免信息泄漏） |
| `POST`，`{}` | `400` + `{"detail":"ticket required"}` | 参数校验语义 |
| `GET` | `404` | **仅接受 POST** |

复现方式（把地址换成实际实例）：

```bash
curl -sS -o /dev/null -w '%{http_code}\n' -X POST "http://<idp-host>:<port>/api/sso/verify" \
  -H 'authorization: Bearer probe' -H 'content-type: application/json' -d '{"ticket":"probe"}'
```

### 1.3 未验证清单（不得写进结论，实施前必须确认）

> **2026-12-09 真机联调后更新**：U1、U3、U5（单次性）**已闭环**（证据见 §1.4）；U4 与 U5 的 TTL 仍**未验证**。

| 编号 | 未验证项 | 影响 | 状态 |
|---|---|---|---|
| ~~**U1**~~ | ~~claims 字段集~~ | 决定能否拿到稳定主体 id、能否做角色映射 | ✅ **已验证**（§1.4）：实得 `username` / `email` / `display_name` / `role` / `user_id`。**有**稳定主体 id（`user_id`），P1 主体绑定可行 |
| ~~U2~~ | ~~注册能力（每系统独立 PSK？）~~ **已澄清**：界面「接入信息」为每个系统单独生成 `共享密钥`（保存后不再显示）、单独的 `回调路径` 与 `落地页`；用户亦确认**可多系统各发一把 PSK** | — | 已解决，见 §2.6 |
| ~~U3~~ | ~~端到端真实免登（点入口 → 落进目标系统）~~ | 证明全链路可用 | ✅ **已验证**（§1.4）：真实身份源 + 部署在测试服的 DataArk，点入口后直接进入运行总览 |
| U4 | ticket 是否绑定「签发目标系统」（A 系统的票据能否换到 B 系统会话） | 跨系统票据重放 | ❌ **未验证**。需两条各带独立 PSK 的接入条目做交叉试验（本次只建了一条）。风险评估见下方说明 |
| ~~U5~~ | ~~ticket 单次性~~ / TTL | 决定落地页的重试/刷新策略与限流窗口 | **单次性 ✅ 已验证**（重放同一 ticket → 401）；**TTL ❌ 未实测**（代码为 60 秒 `sso_codes.py: TTL_SECONDS = 60`，属代码依据，未在实例上测量过期边界） |

> **U1 的作用域**：初版把它当 P0 硬前置，是因为当时想用「稳定主体 id」防冒名；改为**白名单放行**后，
> P0 只依赖 `claims.username`，因此 U1 降级为 **P1 的前置**。真机联调后 U1 已闭环：
> claims 里确实有 `user_id`，所以将来要升级成「主体绑定」（不靠用户名）是**有依据可行**的，
> 但「`user_id` 在改名/重建后是否稳定」仍未知——那是 P1 开工时才需要问的问题。

> **U4 未验证的风险评估（推断，非结论）**：即便票据不绑定系统，攻击者仍需要**目标系统的 PSK**
> 才能调用验票接口；而 PSK 只在服务端使用、不落前端。所以实际风险取决于 PSK 的保管，
> 而不取决于票据是否绑定。若将来把 PSK 下发给多个系统或写进配置文件模板，这个前提就会变。

### 1.4 真机联调结果（2026-12-09，已验证）

环境：身份源 `<idp-host>:19119`；被测系统 DataArk `0.3.0` 以容器跑在同一台测试服
（`18100` 后端 + `18102` 前端静态与 `/api` 同源反代），数据目录独立，未触碰该机上原有的
`0.2.x` 部署（`18098/18099`）。

**① 真实 claims（U1 的证据）**——票据由身份源签发、经回调地址抓到后直接调验票接口：

```json
{"claims":{"username":"admin","email":"admin@nous.local",
           "display_name":"Admin","role":"admin","user_id":"usr_admin"}}
```

三个值得记下来的点：

1. **`claims` 里没有 `landing_path`**。参照实现与本文初版都假设它会下发；实测**不下发**。
   因此落地页只能走默认值（`dataark.sso.default-landing-path`，默认 `/overview`）——
   这个兜底不是"以防万一"，而是**唯一路径**。条目界面上的「落地页」字段（`/tagging/dashboard`）
   在 ticket 模式下**不会**随 claims 传给对方系统。
2. **身份源下发了 `role: "admin"`（小写）**。本实现**刻意忽略**它：角色一律取本地账号原值。
   如果照参照实现"沿用身份源角色"，这里就直接把 IdP 的 admin 映射成本地 ADMIN；
   而且值是小写，还得先做大小写归一才能 `valueOf`——再多为一个错配留下空间。
3. **`username` 就是 `admin`**，与本地管理员**同名**。这不是造的测试数据，是真实撞名场景。

**② 白名单闸门（核心安全断言，已用真实身份源验证）**

| 步骤 | 结果 |
|---|---|
| 未放行时点入口 | **403**，页面显示「该账号未开通统一登录，请使用账号密码登录，或联系管理员开通」 |
| 审计 | `SSO_LOGIN_FAILED / result=FAILED / detail=reason=NOT_ALLOWED`，`actor=admin`（可归属，非 `system`、非匿名） |
| 管理员放行 | `PATCH /auth/users/{id}` → `SSO_LOGIN_ALLOWED_CHANGED / username=a***n,from=false,to=true` |
| 放行后再点入口 | **直接进入运行总览**，无需输密码 |
| 审计 | `SSO_LOGIN_SUCCESS / detail=username=a***n,role=ADMIN,path=existing`；`last_login_at` 同步刷新；`source` 仍为 `password` |

> `path=existing` 说明走的是「本地已存在且已放行 → 用原角色」这条。

**③ 自动建号（换一个普通身份源账号再走一遍）**

| 步骤 | 结果 |
|---|---|
| 用身份源的普通账号 `zhangsan` 点入口 | **直接进入**（不需要先在本系统建号） |
| 建出来的账号 | `role=VIEWER`、`enabled=1`、`sso_login_allowed=1`、`source=sso` |
| 审计 | `SSO_LOGIN_SUCCESS / detail=username=z***n,role=VIEWER,path=provisioned` |
| 应用日志 | `统一登录自动建号 username=z***n role=VIEWER`（用户名脱敏） |

至此**四条账号路径全部在真实身份源上走过**：未放行→403、已放行→按原角色（ADMIN）、
无账号→自动建只读（VIEWER）、无账号且关闭建号→403（后者由接口测试与冒烟覆盖，真机未走）。

**④ 错误语义（与实现假设逐条对齐）**

| 试验 | 实测 |
|---|---|
| 同一 ticket 再换一次 | `401 {"detail":"invalid or expired ticket"}` → **单次性成立** |
| 错 PSK + 同一个（已消费）ticket | `401`，**与票据无效同一文案**（不区分原因，不泄漏"密钥对不对"） |
| 空 body | `400 {"detail":"ticket required"}` |
| 无 `Authorization` | `401` |
| `GET` | `404` |

### 1.5 取证办法（U1/U4/U5 用，二选一）

**办法 A：读部署机代码**（最快，且能确认 U4/U5）

```bash
# 在身份源宿主机上（路径以实际部署为准）
grep -rn "sso/verify" /opt --include=*.py | head
# 找到实现后看三件事：claims 里有哪些字段、ticket 的 TTL 与写入/删除时机、ticket 是否绑定系统标识
```

**办法 B：抓一次真实换票响应**（不改代码，但要重放一次登录）

1. 在身份源「设置 → 外部系统接入」里给一个**测试系统**生成共享密钥（界面称「密钥保存后不再显示」，注意当场复制）；
2. 从身份源点该入口，浏览器会被跳到 `回调路径?ticket=…`——**从地址栏复制 ticket**（ticket 短时有效，别耽误）；
3. 用一把测试 PSK 直接调：

```bash
curl -sS -X POST "http://<idp-host>:<port>/api/sso/verify" \
  -H "authorization: Bearer <测试PSK>" -H 'content-type: application/json' \
  -d '{"ticket":"<从地址栏复制的ticket>"}'
```

拿到响应即为 **U1 的答案**；把同一 ticket 再调一次可验 **U5 单次性**；用 A 系统的 PSK 去验 B 系统的 ticket 可验 **U4**。

> 注意：工具/文档里不要留真实 ticket、PSK 与主机地址（仓库红线）。

---

## 2. 参照实现的方法还原

### 2.1 角色与协议时序

身份源是 **IdP**，被接入系统是 **RP**。方向与身份源那份《外部系统 SSO 免登对接说明》**相反**：

```
用户浏览器                  身份源（IdP）              被接入系统（RP）
   │ ①点顶栏「本系统」入口        │                          │
   │ ─────────────────────────> │ 铸 ticket（U5：短时/单次） │
   │ ②302 → /sso/znws/consume?ticket=...                    │
   │ <───────────────────────── │                          │
   │ ③GET consume?ticket=... ─────────────────────────────> │
   │                            │ ④POST /api/sso/verify     │
   │                            │   Bearer <PSK> {ticket}   │
   │                            │ <──────────────────────── │
   │                            │   {claims:{username,...}} │
   │                            │                          │ ⑤按用户名找/建本地账号
   │                            │                          │ ⑥签本地会话（Set-Cookie）
   │ ⑦302 landing + Set-Cookie <─────────────────────────── │
```

安全边界：**PSK 只在两个后端之间**；浏览器只经手 ticket；身份断言只信 IdP 返回，**绝不接受 URL 里直接带 username**。

### 2.2 收票方代码地图

| 关注点 | 位置 | 做法 |
|---|---|---|
| 配置解析 / 总开关 | `znwsSso.ts:54-73` | `VERIFY_URL`（或 `BASE_URL` 拼 `/api/sso/verify`）+ `SHARED_SECRET`；缺任一即整体关停 |
| 防开放重定向 | `znwsSso.ts:76-87` | 只接受 `startsWith('/')`，拒 `//`、`..`、`://`、控制字符 |
| 验票 | `znwsSso.ts:97-142` | `POST` + `Bearer PSK` + `{ticket}`，**5 秒整请求超时**；401→票据无效、非 2xx→502、无 `claims`→502 |
| 日志脱敏 | `znwsSso.ts:89-91` | 只打印 ticket 前 8 位 |
| 收票路由 | `znwsSsoRoutes.ts:61-140` | 未配置→503；无 ticket→400；失败返回**可读 HTML**（浏览器导航场景） |
| 本地账号 | `authService.ts:156` | 同名且启用→直接用；无且允许自动建号→建 `user` 角色、随机密码立即丢弃；无且不允许→403；停用→403 |
| 会话签发 | `authService.ts:201` | 32 字节 hex token + 内存会话 + `Set-Cookie: HttpOnly; SameSite=Lax` |
| 挂载位置 | `server.ts` diff | 收票路由必须在**静态托管与鉴权闸门之前**接管 |

### 2.3 配置模型

- 落盘：`<stateDirectory>/znws-sso.json`，原子写（tmp + rename）、`chmod 0600`（`configStore.ts:64-69`）。
- **界面保存过即锁定为界面值（含「关闭」）**，不再回落环境变量。实现方式是持久化的 `updatedAt` 标记：
  `uiConfigured = verifyUrl || sharedSecret || updatedAt`（`znwsSsoSettings.ts:129-131`，判定见 `:132-140`）——
  **注意这不是「稀疏存差异」**，见 §6.3 与 §9 严重 2。
- 对外视图**密钥只写不读**：只回 `sharedSecretSet`；并用 `source: ui|env|none` + `active` 表明「现在到底是什么在生效」。
- 密钥更新语义：留空=保持、`null`=清除、新值 < 32 位拒绝（`znwsSsoSettings.ts:92-107`）。

### 2.4 错误语义

| 场景 | HTTP | 用户看到 |
|---|---|---|
| 未配置 / 已关闭 | 503 | 「统一登录未启用」+ 去登录页 |
| 缺 ticket | 400 | 「缺少登录票据」 |
| ticket 无效/过期/已用 | 401 | 「登录票据无效或已过期」 |
| IdP 不可达 / 返回异常 | 502 | 「统一登录服务暂时不可用」 |
| 本地无账号且不自动建号 | 403 | 「请联系管理员开通」 |
| 本地账号停用 | 403 | 「账号已被停用」 |

### 2.5 它做对的六件事（值得保留）

1. 服务间凭据走 PSK，**不出现在 URL**；
2. 只信服务端验票结果，URL 带 username 一律不认；
3. 落地页两端（前端/后端）都做站内相对路径校验；
4. 自动建号**绝不建管理员**，随机密码立即丢弃（该账号只能从 SSO 进）；
5. 日志只记票据前缀；密钥管理面只写不读；
6. 失败返回可读页面而不是 JSON 死路（其部署形态是「服务端直出页面」，与 DataArk 不同，见 §5.3）。

### 2.6 身份源侧的「外部系统接入」注册表（据管理界面证据）

> 证据等级：**界面证据**（截图）+ 用户确认；**代码未验证**（该仓库不含此功能，见 §1.3 U1）。

身份源的「设置 → 外部系统接入」是一张**第三方/内部子应用注册表**，每个接入系统一条记录：

| 字段 | 含义 | 对本项目的意义 |
|---|---|---|
| `key` | 稳定标识（字母/数字/`-`/`_`，创建后不可改） | 我们用 `dataark` |
| `name` | 导航入口文案 | 可写「载数方舟」 |
| `home_url` | 对方系统根地址 | DataArk 的前端地址 |
| `probe_url` | 可选：连通性探测专用地址（容器内访问宿主机时用 `host.docker.internal` 等） | 供其「测试连通」按钮用 |
| `launch_mode` | 打开方式（默认「新窗口打开」） | 无影响 |
| `auth_mode` | **认人方式**：`none` / `ticket` | 必须选 `ticket` |
| `visible_to` | 可见角色（管理员/普通用户）+ 是否允许被 iframe 嵌；**不勾任何角色 = 默认不开放**，再在「角色权限 → 用户卡片」里按人勾选 | 决定谁能看到入口 |
| `auth_config` | JSON；`ticket` 模式下放 `{"psk": "...", "callback_path": "/sso/..."}`；**密钥留空 = 保持已存值** | 与我们的落地路由对应 |

「接入信息」区（复制给目标系统）四项，正好是本方案要消费的全部输入：

| 项 | 示例形态 | 与 DataArk 配置的对应 |
|---|---|---|
| 验票地址 | `http://<idp-host>:<port>/api/sso/verify` | → `dataark.sso.verify-url` |
| 共享密钥 | 由界面「生成共享密钥」，**保存后不再显示** | → `dataark.sso.shared-secret` |
| 回调路径 | `/sso/znws/consume`（每系统可配） | → **DataArk 配成 `/sso/landing`** |
| 落地页 | `/tagging/dashboard`（每系统可配） | → 我们的 `landingPath` 兜底值 |

三个直接结论：

1. **每个系统一把 PSK**（用户已确认）⇒ DataArk 无需与其它系统共享密钥，泄露半径可控；轮换粒度也是单系统。
2. **回调路径可配** ⇒ 我们可以把落地地址直接配成 SPA 路由 `/sso/landing`，**不需要**像参照实现那样另起一个服务端 `/sso/.../consume` 端点。
3. **落地页由身份源侧配置 + claims 里的 `landing_path`** ⇒ 我们仍需自己做站内相对路径校验（身份源侧的"仅站内路径"约束不能当我们的防线）。

> 另注：界面里「SSO 免登对接」是**另一个**侧栏项，对应**反方向**（对方后端持 token 调 `/api/sso/ticket`）。
> 两个方向在同一个产品里并存，别把它们的配置项搞混：`/api/sso/ticket`（我方去换）≠ `/api/sso/verify`（对方来验）。

---

## 3. 协议本质与通用性评估

### 3.1 归类

| 特征 | 该 ticket 模式 | 对应标准里的什么 |
|---|---|---|
| 一次性票据 + 后端内省 | ✅ | 近似 **OAuth2 Token Introspection** 的无 token 版 / **CAS 2.0** `serviceValidate` 变体 |
| 断言签名（JWT/JWKS/XML Signature） | ❌ | OIDC / SAML 的核心 |
| 发现与元数据 | ❌ 手工填 verifyUrl | 必备 |
| 稳定主体标识（`sub`/`NameID`） | ❌ 只有 `username` 字符串 | 必备 |
| 组/角色/属性映射 | ❌（仅 `landing_path`） | 常见能力 |
| 单点登出（SLO / back-channel） | ❌ | 可选但常见 |
| 多身份源并存 | ❌ 单份配置 | 视产品 |

**结论（已验证·源码阅读）**：这是**私有协议**。其安全模型不是「签名断言」，而是「**服务间共享密钥通道 + 一次性票据**」——
信任建立在「双方后端之间的 TLS 通道和那把 PSK」上。内网小生态够用，但**不能声明为标准 SSO**。

### 3.2 通用性评分

| 维度 | 评分 | 说明 |
|---|---|---|
| 换一个**同类系统**复用（同一生态的收票方） | ★★★★☆ | 与业务无关，改 4 个配置项即可；参照实现约 470 行 |
| 换一个**身份源**复用（Keycloak/Azure AD/钉钉） | ★☆☆☆☆ | 协议不兼容，必须整体重写 |
| 多身份源同时接入 | ☆☆☆☆☆ | 单份配置，不支持 |
| 与既有本地账号密码登录并存 | ★★★★★ | 完全并存（参照实现即如此） |
| 安全可审计性 | ★★★☆☆ | 无签名/nonce/audience 校验，审计需自建 |

### 3.3 可复用边界（对 DataArk 的直接含义）

- **可复用（照设计抄）**：协议时序、错误语义表、配置优先级模型、密钥只写不读、防开放重定向、日志脱敏、自动建号角色下限。
- **不可复用（必须重写）**：全部代码（Node/TS → Java 21/Spring Boot 3 + Vue 3）；会话载体（Cookie → Bearer）。
- **必须加强（照抄会出事）**：按用户名绑定（撞库提权，且不止 ADMIN）、无速率限制、无外部主体绑定。

---

## 4. 与 DataArk 现状的差异矩阵

| 关注点 | 参照实现 | DataArk 现状（已验证·源码阅读） | 适配动作 |
|---|---|---|---|
| 会话载体 | `Set-Cookie` + 302 | `Authorization: Bearer` + sessionStorage，**不读 Cookie**（`AuthFilter.java:128-139`） | 前端落地路由 + 票据兑换接口，继续发 Bearer |
| 会话存储 | 内存 Map | 内存 `ConcurrentHashMap` + 12h（`SessionStore`） | 复用 `SessionStore.create()` |
| 登录入口 | 服务端 `GET /sso/.../consume` | SPA `createWebHistory` + 路由守卫（`router/index.ts`） | 新增 `meta.public` 路由 `/sso/landing` |
| 用户/角色 | `user` / `admin` | `ADMIN` / `OPERATOR` / `VIEWER`（`Role.java`） | **显式放行白名单**：`sync_user` 增 `sso_login_allowed`（默认 0），ADMIN 勾选后才认（见 S1） |
| 写操作面 | — | `canWrite()` = ADMIN‖OPERATOR 覆盖绝大多数写接口；`RepairController.confirm` 等**无 ADMIN 门** | 不能用「禁止绑定 ADMIN」了事，见 S1 |
| 用户名规则 | 正则 `^[A-Za-z0-9_.-]{2,32}$` | `validateUsername` **只查审计保留字**、抛 **400**；无格式正则；`ux_sync_user_username` 是**二进制精确唯一索引**，大小写不敏感靠入库前 `toLowerCase`（`AuthService.java:147`） | SSO 路径必须 `toLowerCase(Locale.ROOT)`，并显式处理唯一索引冲突 |
| 配置/密钥落盘 | JSON 文件 0600 | `SecretCipher`（AES-256-GCM，AAD 前缀 `dataark:datasource:`）+ 元数据库；`engine_setting` 键值表 | 见 §6.2（SecretCipher 需加 scope，不能直接复用） |
| 契约门禁 | 无 | `OpenApiContractTest` 双向校验 path；**但不校验 `security`** | 新 path 必须写 `security: []`，否则契约静默失真 |
| 审计 | `console.info` | `AuditLogRepository.record/recordFailure` + `ActorContext`；`DeniedAccessAuditFilter` 对**无会话的 403 故意不记录** | SSO 失败必须自己写审计 |
| CSRF 面 | Cookie ⇒ 需关注 | 无 Cookie ⇒ 天然无 CSRF | 保持无 Cookie |
| 部署形态 | 容器 + 页面 | 仅 `dataark-web` Nginx（**后端无静态托管**，已核实无 `WebMvcConfigurer`/`spring.web.resources`） | 只需核对 Nginx 一条 |

> **一句话**：协议不用改，**会话载体与账号绑定必须改**，另加两项本仓库特有门禁（OpenAPI 契约、审计）。

---

## 5. 可加入性结论与方案选型

### 5.1 结论

**可以加入，且与现有设计兼容**，前提是放弃「照抄 cookie 方案」。理由：

- 现有 Bearer + sessionStorage 模型与 SSO **不冲突**：SSO 只是换一种「证明你是谁」的方式，签发**同样的** token；
- 无 Cookie 反而更简单：不需要 CSRF token、不需要 `SameSite` 权衡、多实例下也不需要粘性会话；
- 风险集中在**账号绑定**与**配置密钥**，都能在本地闭环解决。

### 5.2 三个候选方案

| 方案 | 做法 | 优点 | 缺点 | 判定 |
|---|---|---|---|---|
| **A. 前端落地 + 票据兑换**（推荐） | SPA 公共路由 `/sso/landing?ticket=…` → `POST /api/v1/auth/sso/exchange` → 返回 token → 存 sessionStorage | 不动 ADR-0020 的会话载体；无 Cookie 无 CSRF；后端出口统一 JSON | ticket 会进一次 JS 内存/浏览器历史 | ✅ **采用** |
| B. 服务端 consume + Cookie | 照抄：302 + `Set-Cookie`，`AuthFilter` 增读 Cookie | 与参照实现最像 | 推翻「不读 Cookie」；改全部鉴权测试与冒烟；重开 CSRF 面；前端拦截器要改双载体 | ❌ 弃用 |
| C. 直接上标准 OIDC | Spring Security OAuth2 Client | 真正通用、可换 IdP | 身份源**不支持** OIDC（只有私有 ticket 模式），要对方先改造 | ⏸ 演进方向，非本轮 |

> 关于抽象：**本轮不引入 `SsoProvider` 接口**（单实现的推测性通用化；同类功能 `EngineSettingsService` 也是直接写具体实现）。
> 等真要接第二个 IdP 再抽——那时接口形状由第二个实现倒推，比现在猜更可靠。（**推断**）

### 5.3 与参照实现的关键差异：失败时不返回 HTML

参照实现的落地点是**服务端直出页面**，所以失败回 HTML 是对的。DataArk 的落地点是**已加载的 SPA**：
后端回 HTML 会在 SPA 之上盖一层白底页面，割裂且无法复用前端错误样式。因此 DataArk 的 `exchange` **一律返回统一
`ApiResponse` 错误体**，由落地页组件渲染错误 + 「去登录页」按钮。

### 5.4 推荐方案 A 的端到端时序

```
浏览器                        身份源（IdP）              DataArk 后端
  │ 点入口 ───────────────────> │ 铸 ticket（U5）           │
  │ 302 → /sso/landing?ticket=…│                          │
  │ <──────────────────────────│                          │
  │ SPA 路由 /sso/landing（public）                         │
  │ 立即 history.replaceState 清掉 ticket                    │
  │ POST /api/v1/auth/sso/exchange {ticket} ─────────────> │ ①未配置→503
  │                            │ <── POST /api/sso/verify ─│ ②Bearer PSK，整请求 5s 超时
  │                            │     {claims:{username}}─>│ ③白名单校验 + 账号映射
  │                            │                          │ ④SessionStore.create()
  │ <── 200 {token,expiresAt,user,landingPath} ─────────── │ ⑤审计 SSO_LOGIN_SUCCESS
  │ 存 sessionStorage → router.replace(landingPath)        │
```

失败分支（统一错误体）：

| 场景 | HTTP | 错误码（建议） | 前端表现 |
|---|---|---|---|
| 未配置 / 已关闭 | 503 | `SSO_DISABLED` | 「统一登录未启用」+ 去登录页 |
| 缺 ticket | 400 | `SSO_TICKET_MISSING` | 参数错误提示 |
| 票据无效/已用/过期 | 401 | `SSO_TICKET_INVALID` | 「票据无效或已过期」 |
| IdP 不可达/返回异常 | 502 | `SSO_UPSTREAM_UNAVAILABLE` | 「统一登录服务暂时不可用」 |
| 触发限流 | **429** | `SSO_RATE_LIMITED` | 「稍后重试」+ 去登录页 |
| 本地无账号且未开自动建号 | 403 | `SSO_USER_NOT_PROVISIONED` | 「请联系管理员开通」 |
| 本地账号停用 | 403 | `SSO_USER_DISABLED` | 「账号已被停用」 |
| 本地有同名账号但**未放行统一登录** | 403 | `SSO_LOGIN_NOT_ALLOWED` | 「该账号未开通统一登录，请用密码登录或联系管理员」 |
| 用户名不合法 / 保留字 / 与既有记录冲突 | 403 或 409 | `SSO_USERNAME_INVALID` / `SSO_USERNAME_CONFLICT` | 联系管理员 |

> `AuthFilter` 白名单是**精确前缀匹配**（`equals` 或 `startsWith(prefix + "/")`，`AuthFilter.java:119-126`）。
> 只加 `/api/v1/auth/sso/exchange` 这一条**精确路径**；**不能**把 `/api/v1/auth/sso` 整段放行，
> 否则会把同前缀的管理配置接口一起放开。

---

## 6. 推荐方案详细设计

### 6.1 接口契约（需同步 OpenAPI + API.md）

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| `POST` | `/api/v1/auth/sso/exchange` | **公开** | 入参 `{ticket}`；出参 `{token, expiresAt, user, landingPath}` |
| `GET` | `/api/v1/auth/sso/settings` | ADMIN | **仅 P1**（P0 为 env-only，不提供此接口）；见 §6.2，密钥只回 `secretSet` |

- 出参用**新 DTO `SsoLoginResult`**（4 字段），**不改** `LoginResponse`（3 字段）与前端 `LoginResult` 契约，
  避免动既有登录契约与测试。
- `exchange` **必须 POST + JSON body**（不放 GET query：避免被日志/预取/分享链接记录）。
- **OpenAPI 必须显式写 `security: []`**：契约文件有全局 `security: - bearerAuth: []`，
  公开接口靠 path 内 `security: []` 覆盖（现有 `/v1/auth/login` 即如此，`dataark-api-v1.yaml:67-72`），
  并同步改写那行「除 health 与 auth/login 外都要求登录」的注释。**注意**：`OpenApiContractTest` 只比 path 集合、
  **不校验 `security`**，写漏了**不会变红**，属静默错误——必须人工核对 + 加注释。
- P1 才考虑管理面（`PUT settings`）；**P0 不提供**（见 §6.9）。

### 6.2 配置与密钥（含 SecretCipher 的复用边界）

| 项 | 来源 | 默认 | 说明 |
|---|---|---|---|
| `dataark.sso.enabled` | env `DATAARK_SSO_ENABLED` | `false` | **默认关闭**（fail-closed） |
| `dataark.sso.verify-url` | env | 空 | 必须 `http(s)` 绝对地址；非 https 打 WARN + 审计 |
| `dataark.sso.shared-secret` | env（P0）/ DB（P1） | 空 | ≥ 32 位；只写不读 |
| `dataark.sso.auto-provision` | env | **`true`** | 自动建号固定 `VIEWER`（见下方说明为什么从 `false` 改成 `true`） |
| `dataark.sso.default-landing-path` | env | `/overview` | 站内相对路径 |
| `dataark.sso.issuer` | env | `znws` | 主体绑定的命名空间（P1 才用） |

**P0 = 只读环境变量**（与 `dataark.security.*` 同风格），不建表、不做界面。理由见 §6.9：一次把「配置面 + 界面」
做全，接口面是本仓库同类功能的两倍，会把 P0 从 4–6 人日拖到 7–10 人日。

> **为什么 `auto-provision` 的默认值从 `false` 改成 `true`**（本轮修正）：
> 最初设 `false` 的理由是「影子账号风险高于便利」。但**现在确认平台没有用户管理页面**（§6.10），
> 关掉自动建号 = 新人一个都进不来（连管理员都没地方给他建号，只能手搓 curl）。
> 而自动建号是**安全的**：它只能建 `VIEWER`（只读）、绝不会绑定到本地已有账号、用户名还要过格式与保留字校验。
> 所以这里的取舍不是"安全 vs 便利"，而是"能不能用"。
> **保留 `DATAARK_SSO_AUTO_PROVISION=false` 开关**给要求"先审批再开通"的现场；此时必须配合 §6.10 的用户管理页面使用。

**P1 才落库**，并明确两条：

1. `sso_setting` 用**非稀疏**单行配置（`enabled` 等一律显式落库）。**不要**照搬 `engine_setting` 的
   「只存与默认值不同的项」——那条约定与「界面关闭即锁定」**互斥**：`enabled` 默认 `false`，
   管理员点关闭写入的 `false` 等于默认值、该行会被删，于是回落 env 又把它打开（§9 严重 2）。
2. `SecretCipher` **不能直接复用**，三个原因（`SecretCipher.java`）：
   - `AAD_PREFIX = "dataark:datasource:"`（:32）把 AAD 绑死在数据源语义上；
   - `encrypt(String datasourceId, …)`（:67）的参数名与语义都是数据源；
   - `requireConfigured()`（:115-121）抛 **500** 且文案是「未配置**数据源密码**加密主密钥」。
   
   做法：给 `SecretCipher` 加 `scope`（AAD 前缀 + 错误码/文案按 scope 生成），或独立一个 `SsoSecretCipher`；
   并把「主密钥未配置时设置页不可保存」变成**明确错误码 + 可读提示**，而不是 500。
   同时定义 PSK 解密失败（换环境恢复、主密钥轮换）的错误码，并**降级为「统一登录未启用」+ WARN**，
   绝不能让登录页 500（`decrypt` 现在会抛 `SECRET_DECRYPT_FAILED` 500，必须在本层 catch 掉）。

### 6.3 数据模型（P1 才建）

```sql
-- 统一登录配置：**非稀疏**单行配置，列名/审计列对齐 engine_setting 的约定
CREATE TABLE sso_setting (
  setting_key   TEXT PRIMARY KEY,   -- sso-enabled / verify-url / shared-secret / ...
  setting_value TEXT NOT NULL,
  updated_by    TEXT,               -- 谁改的（engine_setting 已确立该约定：审计要能回答）
  updated_at    TEXT NOT NULL
);
```

- 对齐 `engine_setting` 的 `setting_key/setting_value/updated_by/updated_at` 与「写入必须留 `updated_by`」约定
  （`V021__engine_setting.sql:12,14-19`）——SSO 的 `verify-url`/PSK 比 slot 上限更敏感；
- 每次配置变更写一条**配置变更审计**（不只是登录审计）；
- 库被手工改坏 / 密文解不开时，降级为「未配置 + 告警」，不能让平台挂（与 `EngineSettingsService` 一致）。

`sso_identity`（外部主体绑定）：**U1 确认前不建**。理由见 §9 中等 8：`(issuer, username)` 退化版等价于
「把同一套用户名匹配包了一层表」，对撞库提供的保护为零，先占一个 P1 里程碑反而误导。

### 6.4 后端改造清单（P0）

新增（`com.dataark.server.auth.sso`）：
- `SsoProperties` — `@ConfigurationProperties("dataark.sso")`
- `ZnwsTicketVerifier` — `POST` + Bearer + **`HttpRequest.timeout(5s)` 整请求截止**（不是仅连接超时；
  慢速滴流会让单次 exchange 超过前端 8s，导致「后端已签发会话、浏览器已超时、票据被烧」）
  + 不跟随重定向 + 状态码→错误码映射
- `SsoLoginService` — 账号映射（**白名单校验**：`sso_login_allowed`）、`SessionStore.create()`、审计
- `SsoRateLimiter` — 见 S2（全局令牌桶 + 在飞信号量）
- `dto/SsoExchangeRequest`、`dto/SsoLoginResult`

改动：
- `AuthController` — 增 `POST /sso/exchange`
- `AuthService` — 增 `loginBySso(ExternalIdentity)`（**不经密码/锁定校验**，但必须走 `SessionStore.create()` 与审计）
- `AuthFilter.PUBLIC_PATHS` — 仅加精确路径 `/api/v1/auth/sso/exchange`
- `AuthService.validateUsername` — 复用到 SSO 建号路径（保留字检查，注意它抛 **400**，SSO 侧要映射为 403）

### 6.5 前端改造清单（P0）

- 路由 `/sso/landing`（`meta.public: true`，懒加载）。Nginx 已具备回落：`location /` → `try_files $uri $uri/ /index.html`
  （`nginx.conf:18-20`），内部重写命中 `location = /index.html`（:29-34，带 `no-store` 与安全头）——**已验证**。
- `onMounted`：取 `ticket` → 立即 `history.replaceState` 清 URL → `exchange` → `persist(token,user)` →
  `router.replace(landingPath)`；失败展示错误 + 「去登录页」，**不重试**（票据单次，重试必失败）。
- **防重复消费**：模块级 `let exchanging = false` 守卫 + 入口先清 query。Vue 无 React StrictMode 式双挂载，
  但路由重入/组件重建仍可能触发第二次请求，而票据单次 ⇒ 第二次必 401。
- **`api/http.ts` 必须改**：现有 401 拦截器只豁免 `/auth/login`（`http.ts:45`），而 exchange 的 URL 是
  `/v1/auth/sso/exchange`、不含该串 ⇒ 会命中 `clearAuth()` + `onUnauthorized()`
  （`router/index.ts:146-152` 跳登录页）。后果：**落地页错误态被跳转盖掉**、**已登录用户点一个过期票据会被清掉有效会话**、
  **双击时第二个 401 会把第一个已成功的登录态清掉**。改法：把豁免从「包含 `/auth/login`」改为显式公开接口清单，
  并在前端拦截器测试里补用例。
- 设置界面：**P1**（见 §6.9）；P0 不提供，避免「配置面 + 界面」把工期翻倍。

### 6.6 安全加固清单

#### 6.6.1 先说人话：为什么 SSO 进来必须有一道「谁能进」的闸门

**系统的漏洞点在于：DataArk 认人只认「用户名」这一串字符。**

DataArk 里有一个叫 `admin` 的账号（ADMIN 角色，能管用户、看审计、改引擎设置）和一个叫 `zhangsan` 的账号
（OPERATOR，能建任务、跑补数、确认「删除生产数据」的修复）。这两个账号是**你自己在 DataArk 里建的**。

znws 里也有一套用户，用户名也叫 `zhangsan`、`admin`……但那是**另一套命名空间**，是 znws 管理员随手起的，
跟 DataArk 里谁是管理员**没有任何关系**。

免登链路的做法是：znws 说"我是 `admin`"，DataArk 就按 `admin` 去本地找账号、找到就让他进来。
于是会出现两种事故：

- **事故一（冒名）**：znws 里只要有任何一个用户名恰好叫 `admin` 的账号（离职人员遗留、外包测试号、
  给某人建号时随手敲的），他在 znws 点一下入口，就**直接变成**你 DataArk 的管理员。
- **事故二（误绑）**：你想让运维同事免登，结果本地同名账号是 OPERATOR，他就能确认"删除生产数据"的修复——
  这本来是你只打算给某一个人的权限。

都不是"被黑客攻破"，而是**两套系统的用户名撞在一起**，权限就被顺手交出去了。
内网环境尤其容易发生：账号由 IT 统一建，名字高度雷同。

所以闸门只有一句话：**"这个人能不能用统一登录进来，必须由 DataArk 里的管理员明确勾一次。"**

- 勾了 → 进来，用他原本的角色（管理员放开就是管理员，运维放开就是运维）；
- 没勾 → 拒绝，提示"该账号未开通统一登录，请用密码登录"。

这样撞名最多换来一句"未开通"，不会换来权限。代价是每个要用免登的人，管理员要多点一次勾——
这是本方案唯一增加的日常操作。**若连这一步都不想要**，就用兜底规则：免登进来的人**最高只有"只读"**，
想写数据就用密码登录。

#### 6.6.2 加固清单

| # | 风险 | 加固 | 阶段 |
|---|---|---|---|
| **S1** | **按用户名绑定 ⇒ 撞库 / 冒名**。参照实现按用户名匹配并沿用该账号角色。DataArk 里 **OPERATOR 已能执行「确认修复并删除生产数据」**（`RepairController.confirm` 无 ADMIN 校验，`RepairController.java:58-60`；全仓仅 3 处 ADMIN 门：用户管理、审计查询、引擎设置），所以只「禁止绑定 ADMIN」是**挡错了一半** | **主方案：显式放行白名单**。`sync_user` 增一列 `sso_login_allowed`（默认 `0`）：<br>• 本地有同名账号 且 已放行 且 启用 → 用其原有角色；<br>• 本地有同名账号但**未放行** → 403 `SSO_LOGIN_NOT_ALLOWED`（「该账号未开通统一登录，请用密码登录或联系管理员」）；<br>• 无同名账号 → 开了自动建号则建 `VIEWER`（并置 `sso_login_allowed=1`），否则 403。<br>放行动作只能由 ADMIN 在用户管理里勾选，**谁被放行是显式记录、可审计**。<br>**兜底（不想加列时）**：P0 退化为「SSO 落地角色上限 = VIEWER」，`OPERATOR`/`ADMIN` 一律 403。 | P0 |
| S1-note | 放行后仍有残留风险：ADMIN 误勾到特权账号，则身份源侧同名者可继承其权限 | 属于**管理员显式授权**的可接受风险；建议：① 特权账号默认不放行；② 每次修改放行标记写审计；③ 首次登录打一条显著日志 | P0 |
| S2 | `exchange` 是**公开 XHR**，可脚本化并发；每笔最长占线程 5s ⇒ 200 并发即可打满默认线程池，整站不可用。且**参照实现无速率限制** | **P0：全局令牌桶（不是 per-IP）+ 在飞请求 `Semaphore` 上限 + 整请求 5s 超时 + 失败不重试 + 429 `SSO_RATE_LIMITED` + 审计**。**不要用 per-IP**：同源反代下要么取不到真实 IP（仓库**未配置** `server.forward-headers-strategy`/`remoteip`，`getRemoteAddr()` 恒为反代容器 IP ⇒ 变成全局 10 次/分钟，全员共用），要么 `X-Forwarded-For` 可伪造（`nginx.conf:43` 用 `$proxy_add_x_forwarded_for` 是**追加**，攻击者自带一个值即可每次换 key） | P0 |
| S3 | PSK 走明文 HTTP（身份源实例配置就是 `http://`），一旦被抓包即等于「可替任意用户开登录态」 | **按「生产为内网」前提处理**：P0 不强制 https（内网无证书体系时强上会变成自签证书运维负担），改为三条补偿控制：<br>① 只允许指向**内网固定地址**（保存时校验非公网段/域名白名单可选）；<br>② PSK 支持**一键轮换**（身份源侧即「生成共享密钥」，旧值立即失效）；<br>③ 换票成功/失败/被拒全部留审计，异常增量告警。<br>同时在 RUNBOOK 里写明：「PSK = 可替任意用户开登录态；内网抓包/日志泄漏即等于全线失守；日后若跨网段，必须提级到 https」 | P0 |
| S4 | ticket 出现在浏览器 URL | 现有：`Referrer-Policy: no-referrer`（**注意实现方式**：Nginx 对每个 location 各自 `add_header`（`nginx.conf:68-70` 自己写了「不继承」的坑），`location /` 继承 server 级；**开发态 Vite 无此头**）。追加：落地页不加载第三方资源、立即 `replaceState`、前后端都不落 ticket 明文日志 | P0 |
| S5 | 自动建号会让用户表出现「影子账号」（谁建的、还要不要，半年后说不清） | 默认 `true`（否则新人进不来，见 §6.2），但配三条护栏：① 只能建 `VIEWER`；② `source=sso` 显式标记，用户管理页面可按来源筛选；③ 提供 `DATAARK_SSO_AUTO_PROVISION=false` 让要求先审批的现场收紧 | P0 |
| S6 | 停用/离职后仍能进（IdP 侧还在） | 本地 `enabled=false` 是唯一权威；`exchange` 必须检查；文档写明「停用只能在 DataArk 做」 | P0 |
| S7 | 无登出联动 | 明确不做（IdP 不支持）；本地登出照旧 | — |
| S8 | 审计缺失 | 成功记 `SSO_LOGIN_SUCCESS`、失败记 `SSO_LOGIN_FAILED`（含原因码，用户名脱敏），**不得记成 `system`**。注意全局 `DeniedAccessAuditFilter` 对**无会话的 403 故意不记录**，而 `exchange` 是公开接口 ⇒ **失败审计必须自己写**，否则这条链路完全不可见 | P0 |
| S9 | 用户名大小写/唯一索引 | SSO 路径一律 `toLowerCase(Locale.ROOT)`（`ux_sync_user_username` 是二进制精确唯一索引，见 `V011__auth.sql:23`）；`Admin`→`admin` 不得因此落进既有 ADMIN；插入冲突要映射成明确错误码而不是 500 | P0 |
| S10 | 多实例 | 会话仍在内存（B37 不变）；SSO 本身无状态，不加剧 | 记录 |

### 6.7 测试矩阵

| 层 | 用例 | 断言 |
|---|---|---|
| 后端 | `SsoApiTest` | 成功换票 → 返回 token 且 `GET /auth/me` 可用；票据无效 401；IdP 超时/500 → 502；未配置 → 503；缺 ticket → 400；限流 429 |
| 后端 | **账号策略（重点）** | 自动建号默认开 → 建出 `VIEWER` + `source=sso` + 自动放行；自动建号关 → 403 `SSO_USER_NOT_PROVISIONED`；**本地同名账号未放行 → 403 `SSO_LOGIN_NOT_ALLOWED` + 审计**；**放行后按原角色进入（OPERATOR 置 `sso_login_allowed=1` 即得 OPERATOR，属显式授权）**；**IdP 返回 `Admin` 若本地 `admin` 未放行 → 拒绝，不得到达 ADMIN**；停用 → 403；`system`/`anonymous` → 403；大小写不重复建号 |
| 后端 | 落地页 | `https://evil`、`//evil`、`/a/../b` 一律回落默认 |
| 后端 | 配置面（P1） | 非 ADMIN 403；`GET` 不含密钥；留空保持、`null` 清除、<32 拒绝；非法 URL 400；主密钥未配置时明确错误码而非 500 |
| 后端 | 审计 | 成功/失败/限流各一条；actor 正确；不含 token、密码、完整 ticket |
| 契约 | `OpenApiContractTest` + 人工核对 | 新 path 双向一致**且**有 `security: []`（该测试不校验 security，必须人工） |
| 前端 | `useAuth` + landing 组件 + 拦截器 | 成功落 token 并跳转；失败显示错误且不写 sessionStorage；URL 已被 `replaceState` 清理；**exchange 401 不触发全局登出** |
| 冒烟 | `tests/auth-smoke/run.sh` | **新增假 IdP 桩**（本地起只认固定 PSK 的 `/api/sso/verify`），跑通完整免登链路——**没有这条只能写「未验证」** |
| 恢复 | `tests/backup-restore/run.sh` | 备份是**整库在线备份**（`backup.sh:57-58` 用 sqlite3 `src.backup(dst)`），新表自动纳入、**脚本不必改**；只需加一条：换主密钥恢复后 SSO 应**明确降级**而非 500 |
| E2E | `tests/e2e-browser` | 可选，优先级低于冒烟桩 |

### 6.8 文档与门禁

| 产出 | 说明 |
|---|---|
| `docs/ADR/ADR-0058-sso-ticket-integration.md` | 选 A 的理由、不做 OIDC 的理由、**S1 白名单放行模型（含为什么不是「禁止绑定 ADMIN」）**、默认关闭、P0 env-only 的取舍 |
| **`docs/ADR/ADR-0020-authentication.md` 需更新** | 决策三把公开白名单**逐条列举**（health / login / 非 `/api/`），加 exchange 后该文档失真 ⇒ 追加白名单条目与交叉引用（**不是「不动 ADR-0020」**） |
| `docs/PRD.md` §6.35 | 新增验收项（Q1–Q12），并说明 §6.16 Q2「公开接口」范围已扩大 |
| `docs/API.md` + `docs/openapi/dataark-api-v1.yaml` | 新 path，含 `security: []` 与注释更新 |
| `docs/RUNBOOK.md` | 对接步骤、PSK 轮换、网络可达性、主密钥前置、故障排查 |
| `docs/DEVELOPMENT-PROGRESS.md` | 里程碑行 + 附录 A 新编号（**B70 起**）+ 门禁证据 |
| `tests/ci/check-repo-completeness.sh` | 新增源码/测试/迁移必须被 git 跟踪 |

### 6.9 分期与工作量

先给一个**校准锚点**：本仓库最近一次同类「配置面 + 界面 + 测试」是 engine settings
（后端 502 行 + `EngineSettingsView.vue` 478 行 + 测试 293+144 行 ≈ **1417 行，仅对应 1 个 GET + 1 个 PUT**）。
本功能的 P0 接口面是它的 2 倍以上（公开换票 + 出站客户端 + 会话签发 + 自动建号 + 限流 + 审计 + 落地页 + 假 IdP 桩 + 6 份文档）。

| 阶段 | 范围 | 估算 | 出口条件 |
|---|---|---|---|
| **P0 免登可上线** | `exchange` + 白名单校验（`sso_login_allowed` 迁移 + **默认不放行**）+ 自动建号（`VIEWER`+`source=sso`，默认开）+ 限流 + 审计 + 落地页 + 假 IdP 桩 + 拦截器豁免 + 契约/文档 | **4–6 人日** | 新人可免登看数据；老账号（含 `admin`）不会被冒名；假 IdP 桩下冒烟通过 |
| **P0b 用户管理最小闭环** | 见 §6.10：`PATCH /users/{id}`（角色/启停/放行）+ 重置密码 + 用户管理页 + 护栏（最后一个 ADMIN 不可锁死）+ 变更审计 | **≈ 2 人日** | 管理员能在页面上建号、改角色、勾放行；最后一个 ADMIN 锁不死 |
| **P1 配置面 + 界面** | `sso_setting`（非稀疏 + `updated_by` + 变更审计）、`SecretCipher` scope、SSO 设置卡片、`ui_saved_at` 锁定语义 | **+3–4 人日** | env=true + 界面写 false ⇒ 生效值必须是 false |
| **P1+ 主体绑定** | `sso_identity`（**仅 U1 拿到稳定 subject 后**） | 视 U1 结论 | IdP 造同名账号无法冒名（白名单已先挡住一轮） |
| **不做** | `SsoProvider` 抽象、`settings/probe`、SLO、组/角色映射 | — | 单实现抽象与「探活回显 detail」价值低、面更大 |
| **联调** | 与身份源方确认 U1/U4/U5 并真实走通（U2 已关闭） | 0.5–1 人日 | 留存脱敏的真实 claims 样本 |

> **P0 与 P0b 可以合并成一轮交付（6–8 人日），也可以先上 P0 再补 P0b**。
> 先上 P0 是安全的：此时 SSO 只能给"本地还没有的账号"建只读身份，**没有任何路径能碰到既有账号的权限**——
> 白名单哪怕还没有界面，也已经生效（默认不放行）。
> 但要提醒：**P0 单独上线时，"想给某位运维开免登"这件事做不到**（没页面勾），这是 P0b 的价值所在。

> 白名单那 0.5 人日买到的不是"更安全一点点"，而是**「授权」这件事从隐式变显式**：
> 以前是"用户名撞上就算登录成功"，现在是"管理员勾过才算"。这是本方案里性价比最高的一处改动。

### 6.10 前提缺口：DataArk 目前**没有**用户管理功能

这是本轮发现的一个**独立于 SSO 的既有缺口**，必须先说清楚，否则「白名单」会落在一张纸上。

**现状（已验证·源码阅读）**：

| 层 | 现状 |
|---|---|
| 后端接口 | 只有 `GET /api/v1/auth/users`（列表）与 `POST /api/v1/auth/users`（新建）。**没有**改角色、启停、重置密码、删除，也没有任何「放行统一登录」的接口 |
| 前端 | `api/auth.ts` 里定义了 `listUsers` / `createUser`，但**全仓没有任何地方调用**；路由表里**没有**用户管理页面 |
| 初始账号 | `AdminBootstrap` 首次启动建一个 `admin`；**已有用户时什么都不做**，日志只打印随机初始密码的文件路径 |

**换句话说**：平台出厂就只有**一个管理员账号**，之后想加人只能对着 `POST /api/v1/auth/users` 手搓 HTTP 请求。
这跟 SSO 无关，是本来就该补的功能；而本方案的「白名单勾选」正好落在它上面。

**结论：用户管理页面不是可选项，必须一起做。** 但可以分期——

- **P0**：不做页面，SSO 先只服务「本地还没有账号的人」。自动建号出来的是**只读**账号，
  连放行标记一起置位；老账号（含 bootstrap 的 `admin`）**默认不放行**，继续用密码登录。
  → 这样 P0 上线即可用（新人能免登看数据），**且不存在任何冒名路径**，白名单的"半成品"也伤不到人。
- **P0b（紧随其后，建议同一轮交付）**：补**用户管理最小闭环**——

| 项 | 内容 |
|---|---|
| 后端 | `PATCH /api/v1/auth/users/{id}`：`{displayName?, role?, enabled?, ssoLoginAllowed?}`，仅 ADMIN；**护栏：不能停用/降级最后一个可用的 ADMIN**（否则把自己锁死在系统外） |
| 后端 | `POST /api/v1/auth/users/{id}/password`：管理员重置密码，仅 ADMIN（可选，但新建账号后没有它就只能让用户自己改） |
| 前端 | 用户管理页（ADMIN 可见，放「运维中心」下）：列表显示 用户名 / 显示名 / 角色 / 启用 / **来源（密码·SSO）** / **允许统一登录** / 最近登录；行内操作：改角色、启停、勾选放行、重置密码、新建 |
| 变更审计 | 角色变更、启停、放行标记变更，逐条审计（`USER_ROLE_CHANGED` / `USER_ENABLED_CHANGED` / `SSO_LOGIN_ALLOWED_CHANGED`） |
| 护栏测试 | 最后一个 ADMIN 不可停用/降级；非 ADMIN 调用一律 403；自己不能把自己锁死 |

**「来源」这一列值得单独说**：自动建号产生的是"影子账号"，如果界面上分不清哪些是 SSO 自动来的、哪些是人建的，
半年后没人敢删。加一列 `source`（`password` / `sso`），清理时才有依据。

估算：后端约 200 行 + 测试 150 行，前端约 350 行 + 测试 120 行，**≈ 2 人日**（含护栏与审计）。

---

## 7. 风险登记

| # | 风险 | 概率 | 影响 | 应对 |
|---|---|---|---|---|
| R1 | claims 契约与假设不符（U1） | 中 | 高 | **动工前先抓真实响应**，再定 P1 设计 |
| R2 | 身份源不支持多入口/多系统 | ~~低~~ **已排除** | — | 已确认每系统独立 PSK、独立回调路径与落地页（U2 关闭） |
| R3 | 内网明文 HTTP，PSK 被抓包 | 中 | 高 | 按内网前提接受，三条补偿控制（S3）；跨网段必须提级 https |
| R4 | 自动建号滥用（用户表膨胀） | 中 | 中 | 只能建 `VIEWER` + `source=sso` 标记；用户管理页面可按来源筛选清理（§6.10） |
| R5 | 用户误以为「SSO 登录 = 有权限」 | 高 | 中 | 界面明示角色；自动建号为 VIEWER |
| R6 | 换主密钥/换环境恢复后 PSK 解不开 | 中 | 中 | 降级为「未启用 + WARN」，绝不 500（§6.2） |
| R7 | 照抄引入 Cookie | 中 | 高（推翻 ADR-0020 与既有验收） | 方案 A 明令禁止；评审检查 `AuthFilter` 未读 Cookie |
| R8 | 公开接口被脚本刷爆线程池 | 中 | 高 | S2：全局令牌桶 + 在飞信号量 + 5s 整请求超时 |

---

## 8. 自我审查（第一轮：对自己的方案挑毛病）

1. **「前端交换」比 Cookie 更不安全？** 成立但可接受：ticket 短时单次，风险窗口远小于 12h 会话 Cookie；
   现有登录本来就把 12h token 交给 JS，一致性更好，且**不需要**打开 CSRF 面。配套缓解见 S4。
2. **是否该改成 Cookie「和参照实现一致」？** 不该：会推翻 ADR-0020、影响 Q1–Q15 与 30 项冒烟，
   收益仅是「抄得像」。
3. **白名单加公开接口是否扩大攻击面？** 是，所以必须有 S2；且只放行**精确路径**。
4. **自动建号默认开还是关？** 结论**改成默认开**：最初设关是怕影子账号，但确认平台**没有用户管理页面**后，
   关掉等于新人一个都进不来。而自动建号只能建只读账号、碰不到既有账号的权限，风险其实很低（§6.2、§6.10）。
5. **`landingPath` 该信谁？** 只信后端归一化结果；前端不得直接 `router.replace(route.query.redirect)`。
6. **失败回 JSON 而不是 HTML 是否退步？** 不是，见 §5.3。
7. **是否漏了门禁？** 补了备份（整库、无需改表）、契约（path 双向）、仓库完整性。
8. **是否把「能接 znws」包装成「支持 SSO」？** §3 给了分级评分与三张清单，结论明确为私有协议。

---

## 9. 独立对抗审查与处置（第二轮）

对本文做了**独立对抗式审查**（另起 agent，只读、逐条举证），发现 4 条严重 + 8 条中等 + 7 条轻微，
外加 1 条工作量校准。逐条核实后处置如下（**全部采纳，20/20**）：

| 编号 | 审查发现 | 核实 | 处置（落点） |
|---|---|---|---|
| 严重 1 | 只拦「绑定 ADMIN」漏掉 OPERATOR，而 OPERATOR 能删生产数据（`RepairController.confirm` 无 ADMIN 门） | ✅ 全仓仅 3 处 `canManageUsers()`，写操作面由 `canWrite()` 覆盖 | **采纳**：初版改为「角色上限 VIEWER」；**第三轮据用户反馈再改为「显式放行白名单」**（S1，见 §9.1） |
| 严重 2 | 「只存非默认值」与「界面关闭即锁定」互斥 ⇒ 默认关闭是假的 | ✅ `engine_setting` 稀疏语义 vs 参照实现靠 `updatedAt` 标记 | **采纳**：P0 砍掉设置界面（env-only），P1 改**非稀疏**单行（§6.2、§6.3） |
| 严重 3 | exchange 的 401 会被全局拦截器当成掉登录态（正是我先前已补的那条，审查方读到的是修订前版本） | ✅ `http.ts:45` | **采纳并升级为 P0 必改项**（§6.5，含「双击清掉已成功会话」的后果） |
| 严重 4 | per-IP 限流在同源反代下取不到真实 IP / XFF 可伪造；且公开 XHR 可并发打满线程池 | ✅ 无 `forward-headers-strategy` 配置；`nginx.conf:43` 为追加式 XFF | **采纳**：改**全局令牌桶 + 在飞信号量**（S2） |
| 中等 1 | OpenAPI 全局 `security` 不 override ⇒ 公开接口被标成需鉴权，且测试不校验该字段（静默） | ✅ `dataark-api-v1.yaml:67-72` | **采纳**：显式 `security: []` + 注释 + 人工核对（§6.1） |
| 中等 2 | `SecretCipher` 不适配：AAD 前缀写死数据源、错误文案是数据源、未配主密钥抛 500 | ✅ `AAD_PREFIX="dataark:datasource:"`、`requireConfigured()` 文案 | **采纳**：加 scope 或独立 cipher + 明确错误码 + 降级（§6.2） |
| 中等 3 | 备份判断说错（整库自动覆盖，只是 manifest 的 `table_counts` 硬编码）；真正缺的是「换主密钥后怎么走」 | ✅ `backup.sh:57-58` 整库 backup | **采纳并更正**（§6.7） |
| 中等 4 | `sso_setting` 与 `engine_setting` 不一致，缺 `updated_by`；缺配置变更审计 | ✅ `V021` 有 `updated_by` 且明文约定 | **采纳**（§6.3） |
| 中等 5 | 「大小写不敏感」与「用户名不合法→403」两条假设与代码不符：`validateUsername` 只查保留字且抛 **400**；大小写不敏感靠入库 `toLowerCase`，不是库语义 | ✅ `AuthService.java:147,197-202`、`V011:23` | **采纳**：SSO 路径显式小写 + 冲突映射 + 用例（S9、§6.7） |
| 中等 6 | 「不动 ADR-0020」不成立：其决策三逐条列举了白名单 | ✅ `ADR-0020:42-48` | **采纳**：改为**必须更新** ADR-0020（§6.8） |
| 中等 7 | 方案文档自身违反红线：真实 IP 写进了提交文件 | ✅ `DEVELOPMENT-PROGRESS.md:51` | **采纳**：全文脱敏为 `<idp-host>:<port>`（已改） |
| 中等 8 | `sso_identity` 在 U1 未确认前是空转，却被当成撞库修法 | ✅ 自洽性检查 | **采纳**：U1 前**不建**该表，P0 用「白名单放行」挡住冒名（§6.3）；白名单不依赖 subject，是 U1 之前唯一有效的防线 |
| 轻微 1 | 超时口径没定死：Java 侧必须整请求截止，否则「会话已签、浏览器已超时、票据被烧」 | ✅ | **采纳**：`HttpRequest.timeout(5s)`（§6.4） |
| 轻微 2 | 「后端静态目录」形态在本仓库不存在；Nginx 回落已验证正确 | ✅ 无 `WebMvcConfigurer`/`spring.web.resources` | **采纳**：删掉该待验证项（§6.5） |
| 轻微 3 | 「Referrer-Policy 全局」表述不严谨：是各 location 手抄 + server 级兜底，开发态没有 | ✅ `nginx.conf:68-73` 自述该坑 | **采纳**：措辞修正（S4） |
| 轻微 4 | 「60 秒/单次」是反方向实现的属性，ticket 模式未实测 | ✅ 本地仓无该实现 | **采纳**：移入未验证 **U5**（§1.3） |
| 轻微 5 | `SsoProvider` 是单实现的推测性通用化 | ✅ | **采纳**：P0 删掉（§5.2、§6.9） |
| 轻微 6 | `settings/probe` 价值低且回显 `detail` 有信息泄漏面 | ✅ | **采纳**：不做（§6.9） |
| 轻微 7 | 出参形状三处自相矛盾 | ✅ | **采纳**：明确新 DTO `SsoLoginResult`、不改登录契约（§6.1） |
| 工作量 | 3–5 人日对照 engine settings（1417 行 / 1GET+1PUT）偏低 | ✅ | **采纳**：P0（env-only）4–6；带界面 7–10（§6.9） |

### 9.1 第三轮：用户反馈与新证据带来的修订

用户补充了三条信息，方案据此调整：

| # | 新信息 | 对方案的影响 |
|---|---|---|
| 1 | **身份源「外部系统接入」界面**（两张截图） | U2 关闭：每系统独立 PSK / 回调路径 / 落地页；新增 §2.6 注册表模型。**回调路径可配**这一条让方案更简单——DataArk 直接把回调配成 SPA 路由 `/sso/landing`，不必再建服务端 consume 端点 |
| 2 | **「可以多系统各发一把 PSK」**（口头确认） | 与截图互证，PSK 泄露半径 = 单系统；R2 风险关闭 |
| 3 | **生产只有内网** | S3 从「强制 https」改为「内网接受明文 + 三条补偿控制（固定内网地址、PSK 一键轮换、换票审计告警）」 |
| 4 | **用户不理解「SSO 只能落到 VIEWER」** | 说明上一版把取舍讲得太技术化。**改用「显式放行白名单」**：ADMIN 勾过才认（§6.6.1 用大白话解释了撞名事故）。比「一刀切只读」更实用——运维也能免登，且"谁能进"是可审计的显式记录 |

### 9.2 第四轮：用户指出「平台没有用户管理功能」

| # | 新信息 | 核对结果 | 影响 |
|---|---|---|---|
| 1 | 用户确认**闸门选白名单** | — | 方案主线确定，§6.6 S1 定稿 |
| 2 | 用户说**平台好像没有用户管理** | **属实**（`listUsers`/`createUser` 从未被调用；无用户管理路由/页面；后端只有 `GET`/`POST /users`，没有改角色/启停/重置密码） | 新增 §6.10，把「用户管理最小闭环」立为 P0b；白名单的勾选**必须**伴随这个页面才有意义 |
| 3 | 用户问**自动建号默认关是什么意思** | 说明我给的是术语、没讲人话 | 重写为"没有本地账号时，要不要自动给他建一个只读账号"，并据此把默认值改为 `true`（§6.2 方框） |

**这一轮暴露的是我自己的疏漏**：上一版反复写「ADMIN 在用户管理里勾选」，却没核对这个页面**根本不存在**。
教训：写方案时凡出现「让管理员在某页面做某事」，都要先确认那个页面在不在——否则整段设计悬空。

**连带修正**：`auto-provision` 默认值 `false → true`。理由不是"放松安全"，而是原来那个默认值会导致
**功能不可用**（没有建号入口 + 不允许自动建号 = 谁都进不来）。而自动建号只能产生只读身份，冒不了名。

**为什么这一轮改动值得记下来**：上一版的「只读」方案在安全上没问题，但它是**用牺牲可用性来回避建模**
（把"这个人该不该有权限"这件事整个跳过了）。白名单模型只多一列 + 一个勾选，却把「授权」变成显式动作，
既保住免登的实用性，也让"谁被放行"进了审计。**代价是多 0.5 人日。**

**审查结论**：方案经修订后**可以进入实施**，但受三条硬前置约束——

1. P0 必须有「谁能用免登进来」的闸门：**显式放行白名单**（首选）；不想加列则退化为「角色上限 VIEWER」；
2. 若同时做设置界面，必须用**非稀疏**存储 + 显式 `ui_saved_at`，否则「默认关闭」不成立；
3. `http.ts` 401 豁免与「全局令牌桶 + 在飞信号量」必须进 P0，不能推到 P1。

**关于 U1 的作用域（第三轮的结论之一）**：初版把 U1 当成 P0 的硬前置，是因为当时打算用「稳定主体 id」来防冒名。
改成白名单后，**P0 只依赖 `claims.username`**——而这已由参照实现的代码实证（`znwsSsoRoutes.ts:102`）。
所以 U1 降级为 **P1 的前置**：它决定「主体绑定 / 角色映射」是否值得做，不再决定 P0 能否开工。
U4/U5 同理：按保守假设（票据短时、单次、只用于本系统）+ 假桩验证即可，文档里如实标**未验证**。

---

## 10. 实施前需确认的问题

**已澄清**：
- ~~能否多系统各发一把 PSK~~ → **可以**，每系统独立 `共享密钥` + 独立回调路径 + 独立落地页。
- ~~生产是否 https~~ → **内网为主**，按 S3 的三条补偿控制处理，不强制 https。
- ~~闸门选哪种~~ → **白名单放行**（用户已确认）。
- ~~自动建号默认值~~ → **默认开**，只能建只读账号（理由见 §6.2）。

**仍需确认**：

1. **（对方/取证）** ~~`POST /api/sso/verify` 返回的 `claims` 完整字段？有无稳定主体 id？~~ **已闭环（见 §1.4）**：
   实得 `username` / `email` / `display_name` / `role` / `user_id`，有稳定主体 id。
   新问题（P1 才需要）：`user_id` 在改名/重建后是否稳定。
   注：这套「外部系统接入」的代码不在 `D:\workspace\zproject\znws` 里（只有反方向的 `/api/sso/ticket`），
   要代码级确认得看**部署机**（`grep -rn "sso/verify" /opt`）。
2. **（对方）** ticket 是否绑定目标系统？TTL 与单次性如何？（U4、U5）
3. **（我方）** 用户管理（§6.10）是**同一轮一起做**（6–8 人日一次交付），还是**先上 P0 再补 P0b**
   （先上 P0 时，"给运维开免登"暂时做不到）？
4. **（我方）** 自动建号是否就直接按"开"上线？还是先按关 + 手工审批（那就必须先有 §6.10 的页面）？
5. **（我方）** P0 是否接受 env-only 配置（SSO 参数走环境变量、无界面）？若要一次带 SSO 设置界面，再 +3–4 人日。

---

## 11. 实施 checklist（P0）

- [x] U1 真实 claims 样本归档并据此复核账号映射与错误码 —— **已完成**（2026-12-09 真机联调，见 §1.4）
- [ ] `SsoProperties` + `ZnwsTicketVerifier`（整请求 5s）+ `SsoLoginService` + `SsoRateLimiter` + 单测
- [ ] `AuthController` exchange（新 DTO `SsoLoginResult`）+ `AuthFilter` 精确白名单
- [ ] **迁移：`sync_user` 增 `sso_login_allowed`（默认 0）与 `source`（`password`/`sso`）**
- [ ] 白名单校验（未放行一律 403）/ 自动建号默认开且只建 VIEWER / 小写归一 / 保留字复用 / 唯一索引冲突映射
- [ ] 审计：成功、失败、限流三类，均不得记成 `system`
- [ ] 前端 `/sso/landing` + `useAuth.loginWithSsoTicket` + **`http.ts` 401 豁免**
- [ ] **P0b：`PATCH /users/{id}`（角色/启停/放行）+ 重置密码 + 用户管理页 + 最后一个 ADMIN 锁不死护栏**
- [ ] OpenAPI（含 `security: []`）+ API.md + PRD §6.35 + ADR-0058 + **更新 ADR-0020** + RUNBOOK + DEVELOPMENT-PROGRESS（B70+）
- [ ] `tests/auth-smoke` 增加假 IdP 桩与免登断言
- [ ] 三门禁实跑并贴真实输出：`mvn verify`、`pnpm typecheck/test/build`、`bash tests/auth-smoke/run.sh`
