# ADR-0004：数据源持久化、凭据加密与连接探测策略

- 状态：已接受
- 日期：2026-11-24
- 关联：T002；`docs/API.md` §4.2、`docs/ARCHITECTURE.md`

## 背景

T002 需要落地数据源管理：MySQL/Doris 配置 CRUD、密码加密、连接测试与错误诊断。
约束：单节点部署、SQLite 元数据库、不得回显明文密码、不得把“连不上”显示成成功。

## 决策

### 1. 元数据库：SQLite + 自研最小迁移器

- SQLite 以 WAL 模式运行，连接池固定为 1（管理端并发低，避免多写连接触发 `SQLITE_BUSY`）；
- 外键在每个连接上开启，删除数据源时级联删除密文；
- **不使用 Flyway**：Boot 3.5 管理的 Flyway 11.7.2 社区版核心包不含 SQLite 支持
  （已解包核对，0 个 SQLite 类），Teams 特性与额外数据库模块均不可用；
- 改用 `db/migration/V*__*.sql` + `sync_schema_history` 的最小迁移器：
  版本排序、SHA-256 校验和、单文件事务、乱序补丁拒绝、失败即回滚。
  代码约 200 行且全部有测试覆盖。

**退出路径**：若后续迁移到 PostgreSQL（多节点），改用 Flyway（官方支持），
迁移脚本可复用，历史表需要一次性迁移。

### 2. 凭据加密：AES-256-GCM + AAD 绑定

- 主密钥来自 `DATAARK_MASTER_KEY`（Base64 的 32 字节），**没有默认值**；
- 每次加密使用 12 字节随机 nonce，密文与 nonce 分列存储，记录 `key_id`；
- AAD = `dataark:datasource:<id>`，防止把 A 的密文搬到 B 记录仍能解密；
- 未配置主密钥时返回 `MASTER_KEY_MISSING`，拒绝保存/读取，**不提供明文降级**；
- 密钥轮换（多版本并存）不在 T002 范围，`key_id` 不匹配时提示重新录入密码。

### 3. 连接探测：分级、可测试、可解释

- MySQL：TCP → JDBC 认证 + `SELECT 1`；
- Doris：TCP → JDBC 认证 + `SELECT 1`（FE 9030）→ FE HTTP `/api/health`（8030，Stream Load 入口）；
- 任一步失败即停止，后续步骤显式 `SKIPPED`，不出现“部分成功”；
- 失败原因只基于异常类型 / SQLState / vendor code 映射，不回传原始异常文本
  （避免把主机、账号、连接串带进响应）；
- 探测能力通过 `TcpProbe` / `JdbcProbe` / `HttpProbe` 三个接口注入，
  单元测试用假实现覆盖编排，真实网络用“本机已关闭端口”验证失败路径。

### 4. JDBC URL 由服务端拼装

- 用户只能提交 host/port/database/username/password，不能提交 JDBC URL 或任意连接属性；
- URL 固定附加安全参数：`allowLoadLocalInfile=false`、`allowUrlInLocalInfile=false`、
  `autoDeserialize=false`；
- 库名限制为标识符字符，防止通过 URL 查询参数注入；
- `allowPublicKeyRetrieval` 默认开启（兼容非 TLS 下的 `caching_sha2_password`），
  具备 TLS 时应通过 `DATAARK_PROBE_ALLOW_PUBLIC_KEY_RETRIEVAL=false` 关闭。

### 5. SSRF 边界

本平台的产品目的就是连接内网数据库，因此**默认不禁止内网地址**。收敛手段是：

1. 严格校验 host 形态，禁止 URL 形式；
2. 拒绝云元数据地址（169.254.0.0/16 等最典型 SSRF 目标）；
3. HTTP 探测不跟随重定向；
4. 可选 `DATAARK_ALLOWED_HOSTS` 白名单，生产部署应配置。

## 后果

- 数据源列表/详情/测试结果都不会出现密码字段，前端编辑表单不回显密码；
- 修改连接信息会重置 `status=UNKNOWN`，页面不会显示过期结论；
- 未配置主密钥的部署仍可启动（健康检查可用），但保存数据源会明确失败；
- 单连接池意味着长事务会阻塞其它请求，T002 的所有写操作都是短事务，可接受；
  若后续出现长耗时导入，需拆分为独立连接或迁移 PostgreSQL。
- Doris HTTP 检查只证明 FE HTTP 端口可达，**不代表 Base/Stream Load 写入权限已验证**，
  写入能力在 T007 单独验证。
