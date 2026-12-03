# ADR-0005：构建体积优化（前端按需引入 + 后端 jlink 运行镜像）

- 状态：已接受
- 日期：2026-11-24
- 关联：T002 收尾优化；`deploy/docker/server/Dockerfile`、`frontend/vite.config.ts`

## 背景

T002 完成后有两处体积问题被记录为风险：

1. 前端主包 982 kB（gzip 328 kB），CSS 335 kB —— Element Plus 全量注册；
2. `dataark-server` 镜像 560 MB —— Ubuntu 基础 JRE 485 MB，且 `chown -R` 复制了 40 MB 的 jar 层。

## 决策

### 1. 前端：编译期按需引入

- 使用 `unplugin-vue-components@28.8.0` + `ElementPlusResolver({ importStyle: 'css' })`：
  模板中的 `el-*` 组件与 `v-loading` 指令在编译期改写为具体模块与样式；
- 移除 `main.ts` 中的 `app.use(ElementPlus)` 与 `element-plus/dist/index.css`；
- 语言包通过根节点 `<el-config-provider :locale="zhCn">` 提供；
- 命令式组件（`ElMessage` / `ElMessageBox`）不经模板编译，因此在 `utils/feedback.ts`
  显式从 `element-plus/es/components/...` 引入并附带 `style/css`；
- `dts: false`：不生成 `components.d.ts`，模板类型检查保持默认（非 strictTemplates）；
- 样式顺序：`base.css` 在 `main.ts` 中最后引入，保证 `--el-color-primary` 等主题覆盖生效
  （已在浏览器中核对 primary 按钮实际颜色）。

**效果（实测）**：入口 JS 982 kB → 209 kB（gzip 81.7 kB），样式 335 kB → 43 kB（gzip 7.2 kB）；
数据源页独立分包 264 kB / 71 kB CSS，首屏不再加载；>500 kB 的分块警告消失。

### 2. 后端：jlink 定制运行时

- 构建阶段：`maven:3.9-eclipse-temurin-21` + BuildKit 缓存挂载 `/root/.m2`；
- 运行阶段：`jlink --add-modules <最小集合> --strip-debug --no-man-pages --no-header-files --compress=zip-6`；
- 最终镜像基于 `alpine:3.21`，不安装任何 apk 包（CA 证书从 JDK 镜像复制），
  `COPY --chown` 消除多余的 chown 层；
- 非 root（uid/gid 10001）+ `HEALTHCHECK`（读取 `/api/v1/health`）；
- 模块集合：`java.base,java.desktop,java.instrument,java.logging,java.management,java.naming,
  java.security.jgss,java.security.sasl,java.sql,java.transaction.xa,java.xml,java.xml.crypto,
  jdk.crypto.ec,jdk.unsupported,jdk.zipfs`。`java.desktop` 是 Spring 通过
  `java.beans.Introspector` 做 bean 内省所必需，不能省略。

**效果（实测，`docker image inspect .Size`）**：`dataark-server` 560 MB → 193 MB（降 65.6%，
其中定制 JRE 59 MB、应用 jar 40.6 MB）；容器启动、健康检查、SQLite 写入（musl 原生库）、
真实 MySQL JDBC 连接测试、重启后数据持久化均通过。

## 风险与约束

1. **模块清单是人工白名单**：后续引入依赖（如 XML 处理、JMX、HTTP/2、脚本引擎）若需要
   `java.compiler`、`java.scripting`、`java.net.http` 等模块，运行期会抛
   `NoClassDefFoundError`/`Module not found`。约定：新增依赖后必须重建镜像并跑一次
   容器内冒烟（health + 数据源 CRUD + 连接测试），失败时把模块加入清单并更新本 ADR。
2. `v-loading` 等指令依赖 resolver 的 `directives: true`（28.8.0 默认开启）；
   升级 unplugin 大版本需重新验证指令与样式的解析结果。
3. 命令式组件需要显式样式导入，新增命令式组件（如 ElNotification）时必须同步补 style。
4. 前端按需引入后 Element Plus 版本升级需回归：组件样式、语言包路径、深路径导入均可能变化。
