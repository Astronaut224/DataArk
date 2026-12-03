# ADR-0003：健康检查契约、统一响应与同源访问策略

- 状态：已接受
- 日期：2026-11-23
- 关联：`docs/API.md`、`docs/openapi/dataark-api-v1.yaml`

## 背景

T001 需要前后端健康检查与最小首页。可选方案：

- A. 直接启用 Spring Boot Actuator `/actuator/health`；
- B. 自定义 `/api/v1/health` + 统一响应包装；
- C. 两者都上。

同时需要决定开发期跨域方案（CORS vs 代理）。

## 决策

1. **自定义 `GET /api/v1/health`**，返回统一包装 `code/message/data/traceId`；
   T001 不引入 Actuator。
2. 健康数据只包含进程自述信息（status/application/version/profile/javaVersion/startedAt/uptimeSeconds）。
3. 版本号通过 `spring-boot-starter-parent` 的资源过滤（`@project.version@`）注入，
   代码中不重复维护版本常量；集成测试用正则校验，防止过滤失效时返回占位符。
4. `traceId`：`TraceIdFilter`（最高优先级）复用合法 `X-Trace-Id`，否则生成 UUID；
   写 MDC（日志模板 `%X{traceId:-}`）+ 响应头 + 响应体，三处一致；
   非法值（含空格/特殊字符/超长）一律替换，防日志注入。
5. **不使用 CORS**：开发期 Vite `/api` 代理，生产期 Nginx 同源反代。

## 理由

- Actuator 的 `health` 默认聚合外部依赖（DB 等），T001 还没有任何依赖，
  过早引入会产生“依赖未配置但状态 200”的误导，也让响应结构偏离全站统一包装。
- 自建接口能显式标注 `UP` 仅代表 liveness，并在 T002 扩展为依赖分级探测，
  不改变现有字段语义。
- 同源代理避免 CORS 白名单配置错误和生产环境放宽 `Access-Control-Allow-Origin` 的风险，
  也便于后续启用 Cookie/CSRF 策略。
- traceId 三处一致是排障刚需，且过滤上游非法值是低成本的安全加固。

## 后果

- 容器探针可先使用 `/api/v1/health`；后续如需 Kubernetes 标准语义，
  再评估增加 `/actuator/health/{liveness,readiness}`（需新 ADR）。
- 前端 `fetchHealth()` 做契约校验：`code !== "OK"` 或缺 `data.status` 时抛 `contract` 错误，
  避免契约漂移被当作“健康”。
- `version` 字段依赖 Maven 资源过滤；直接用 IDE 不加 Maven 构建运行时会得到
  `@project.version@`，集成测试会失败以暴露问题。正确做法见 README。
- 代理配置分散在 `frontend/vite.config.ts` 与 `deploy/docker/web/nginx.conf` 两处，
  变更 `API` 前缀时需同步修改（已在文档标注）。
