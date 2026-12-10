# 视觉升级证据（2026-12-10）

本目录是 [ADR-0059](../ADR/ADR-0059-visual-design-system.md) 的视觉证据，**不是**功能验收证据
（功能验收看 `pnpm test` 与后端 `mvn verify`）。

证据分两级，口径不同，不要混用：

| 级别 | 目录 | 前端形态 | 后端 | 能证明什么 |
|---|---|---|---|---|
| **A. 生产镜像 + 真实数据** | `2026-12-10/production/` | `dataark-web` 镜像（nginx 1.27.5 + 容器内 pnpm build 产物） | 真实 `dataark-server` 0.3.0（JDK 21 容器）+ 真实 MySQL 8.0.46 | 打包产物与 Nginx 下的布局、数据链路、登录/鉴权、空态与失败态、深色 |
| B. 前后对比 | `2026-12-10/compare-*.jpg` | `vite dev` | 外部临时假接口（不在仓库内） | 优化前后的视觉差异（同一份数据、同一视口） |

---

## A. 生产镜像 + 真实数据（2026-12-10 复核，已验证）

环境（本机 Docker Desktop 29.9.2）：

```
dataark-web    : dataark/dataark-web:verify-ui     （仓库真实 Dockerfile 多阶段构建）
                 构建参数 VERSION=0.3.0 / COMMIT=$(git rev-parse --short HEAD)
                 nginx 1.27.5 + 容器内 pnpm build 的 dist；宿主 18098 → 容器 80
dataark-server : eclipse-temurin:21-jre + backend/dataark-server/target/dataark-server.jar
                 （**同一个 jar**，后端本轮未改动）；宿主 18099 → 容器 8080
MySQL          : mysql:8.0.46，库 hg_data，表 t_order(5 行) / t_order_item(3 行)，
                 探针账号 ark 具备 SELECT/SHOW DATABASES/REPLICATION CLIENT/SLAVE/RELOAD
```

**已验证的链路（curl + 浏览器双路径）**

| 步骤 | 结果 |
|---|---|
| `GET /api/v1/health`（经 nginx 反代） | `{"status":"UP","version":"0.3.0","javaVersion":"21.0.13.1"}` |
| 未登录访问 `/overview` | 被守卫带到 `/login`，登录表单存在 |
| 真实密码登录 | 201 + 64 字符 token；进入 `/overview`，页脚 `v0.3.0`，用户区显示角色 |
| 新建 MySQL 数据源 | 201，`secretConfigured=true`；**密码 AES-GCM 加密入库**，接口不回显 |
| 连接测试（真实 JDBC） | `TCP PASS` → `JDBC PASS：MySQL 8.0.46` → `CDC 权限预检 PASS（四项权限齐备）` → `binlog 配置预检 PASS` |
| 探测结果落库 | `status=UP`、`capabilities={jdbc:OK, cdc:OK, streamLoad:NOT_TESTED}` |
| 元数据读取 | 2 张表；`t_order` 6 列 + 索引 `PRIMARY/idx_order_no`（真实 DDL 由 MySQL 读） |
| 新建 Doris 数据源（不可达） | 201；自动探测后 `status=DOWN`、能力 `NOT_TESTED`（**失败态是真实的**） |
| 新建任务（MySQL→Doris，5 列映射） | 201，`currentVersion=1` |
| 数据浏览「结构」页签 | 6 列 + 2 索引渲染；**无 DDL 是正确的**——MySQL 场景后端不返回 `ddl` 字段（Doris 专属） |
| 数据浏览「数据」页签 | 真实 `SELECT` 结果 5 行落表；审计记 `table=t_order,rows=5,truncated=false` |
| 审计日志 | 7 条真实动作：登录成功（用户名脱敏 `a***n`）、DATASOURCE_CREATE×2、DATASOURCE_TEST、TASK_CREATE、DATASOURCE_QUERY×3 |
| nginx 行为 | `/index.html` 200 text/html；`/ops/recovery` 深链 200；**缺失 chunk → 404**（非 200+HTML）；`/brand/dataark-mark.png` 200 image/png 298KB |
| 布局（2048×994 / 1280×800） | 全部页面 `scrollWidth === clientWidth`，无越界元素 |
| 深色（生产镜像） | `--el-color-primary = #f0a04b`、`--da-surface = #1a1d22` |
| 弹窗（真实映射数据） | 任务编辑 817px ≤ 视口 982px，5 条列映射行完整可见 |

**仍未验证（不得写成结论）**

- **没有 Doris 实例**：Doris 数据源故意指向不存在的主机，因此只验证了失败态；
  **真实同步、补数、核对、多余键修复的落数链路没有跑**（需要 Doris FE/BE，属 E2E 范畴）。
- **没有 Flink**：引擎未配置，容量卡片、checkpoint、吞吐趋势在生产复核里都是「未接入/未配置」
  的真实空态（这本身是有效验证——空态不是假数据），但**有数据时的图表已在 B 级证据里验证过**。
- 提交/停止/恢复等运行态操作未跑（无 Flink）。
- 只做了 Chrome 内核（ego lite）与两个视口；未覆盖 Firefox/Safari、125% 系统缩放、
  真实触控板滚动手感。

---

## B. 前后对比（同数据、同视口）

| 文件 | 页面 | 主要变化 |
|---|---|---|
| `compare-overview.jpg` | 运行总览 | KPI 度量卡（左侧状态刻度）、趋势图补基线与网格、容量占用条、一句话结论状态条 |
| `compare-tasks.jpg` | 同步任务 | 页头眉标 + 下划线导航、表格套面板外框、运行状态改为「点 + 标签」 |
| `compare-task-detail.jpg` | 任务详情 | 三张卡统一为「标题条 + 发丝线 + body」骨架、链路等宽、页签内表格外框 |
| `compare-datasources.jpg` | 数据源 | 类型胶囊、能力状态点、地址/账号等宽、发丝线分区 |
| `compare-migration.jpg` | Kettle 迁移 | 上传区改为精确虚线投放区、左列记录列表带琥珀导轨 |
| `compare-ops-environment.jpg` | 运维中心 · 运行环境 | 健康状态条、4 列键值事实、子导航条 |
| `compare-ops-audit.jpg` | 运维中心 · 审计日志 | 筛选工具条、表格面板、详情抽屉键值列表 |
| `compare-login.jpg` | 登录页 | 石墨品牌面板（琥珀刻度）+ 表单卡，替换「DA」蓝色方块 |
| `after-overview-dark.jpg` / `after-tasks-dark.jpg` | 深色 | 主色提亮为 `#f0a04b`，层级靠表面色差 |
| `after-dialog-task-edit.jpg` / `...-dark.jpg` | 任务编辑弹窗 | 四段式表单 + 列映射行 |

> 截图里出现的 `mysql-source.internal` / `doris-fe.internal` 是**不可解析的占位域名**，
> `da-mysql:3306` 是验证用 Docker 网络的容器别名；都不是任何现场环境的主机或地址。
> B 级截图的数据来自临时假接口（6 任务 / 4 数据源 / 12 条审计），账号与库表均为演示数据。

## 复现命令

```bash
# A 级（生产镜像 + 真实后端）
cd frontend && pnpm build                      # 或直接交给下面的 docker build
docker build -f deploy/docker/web/Dockerfile -t dataark/dataark-web:verify-ui \
  --build-arg VERSION=0.3.0 --build-arg COMMIT=$(git rev-parse --short HEAD) .
docker network create dataark-verify
docker run -d --name da-mysql --network dataark-verify -e MYSQL_ROOT_PASSWORD=... mysql:8.0
docker run -d --name dataark-server --network dataark-verify \
  -e DATAARK_MASTER_KEY=$(openssl rand -base64 32) -e DATAARK_ADMIN_PASSWORD=... \
  -v "$PWD/backend/dataark-server/target/dataark-server.jar:/app/dataark-server.jar:ro" \
  eclipse-temurin:21-jre java -jar /app/dataark-server.jar
docker run -d --name dataark-web --network dataark-verify -p 18098:80 dataark/dataark-web:verify-ui
# 然后浏览器打开 http://127.0.0.1:18098
```
