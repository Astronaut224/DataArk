# ADR-0038 浏览器 E2E：stub 引擎 + 容器化后端 + 真实登录

- 状态：已采纳（B09）
- 日期：2026-11-25
- 相关：[ADR-0035 仓库完整性门禁](ADR-0035-repo-completeness-gate.md)、
  [ADR-0036 先起后停切换](ADR-0036-switchover-dual-run.md)、
  [ADR-0037 多余键修复](ADR-0037-extra-key-repair.md)

## 背景

到 B64 为止，前端有 125 个组件级用例（jsdom），但它们证明不了三件事：

1. **真实渲染**：布局、折叠、弹窗层级、Element Plus 的实际 DOM 结构与 jsdom 有差异；
2. **真实链路**：`前端 → HTTP → 后端 → 状态机 → 引擎适配层 → 回写 → 界面`；
3. **真实时序**：状态是"过一会儿才变"的，jsdom 里断言的是"调过一次接口"。

B09 的验收口径是"启动 → RUNNING → 停止 → STOPPED"，它本质上是**时序**断言。
这条任务在台账上挂了很久，原因不是难写，而是缺环境：本机没有 Flink、没有 Doris。

## 决策

### 1. 容器里跑后端，而不是给平台加"假引擎"开关

平台用 `ProcessBuilder` 直接执行 `bin/flink-cdc.sh`。Windows 无法直接执行 `.sh`，
所以本机跑后端必然在提交这一步失败。

考虑过的两个方案：

| 方案 | 问题 |
|---|---|
| 在 `CdcEngineClient` 上加一个 stub 实现，用配置开关切换 | **测试后门进生产代码**：开关一旦被误开，平台会"假装提交成功"，这是最危险的一类假象（违反 AGENTS.md「禁止虚报成功」） |
| 后端跑在 Linux 容器里，`flink-cdc-home` 指向假 CLI | 生产代码零改动，`.sh` 原生可执行，最接近真实部署 |

选后者。容器用本地已有的 `eclipse-temurin:21-jre`（不引入新依赖、不拉镜像）。

### 2. 假引擎必须是"外部进程 + 外部 HTTP"，不能是进程内的桩

`tests/e2e-browser/stub-engine/` 只做两件事：

- `flink-cdc/bin/flink-cdc.sh`：打印 `Job ID: <32位十六进制>`（平台的正则），
  并把作业状态写进**共享状态目录**；
- `flink-rest.py`：实现平台真正用到的四个端点（`/overview`、`/taskmanagers`、
  `/jobs/{id}`、`POST /jobs/{id}/stop`、保存点查询、`PATCH ...?mode=cancel`）。

为什么值得这么麻烦：状态是**跨进程**演化的（CLI 写、REST 读、平台轮询），
这与真实环境的时序结构一致。进程内的桩只能证明"函数被调用了"，证明不了"过一会儿会变"。

`/taskmanagers` 故意返回空数组：平台的 `clusterResources()` 会降级为
`ClusterResources.unknown()`，准入只看 slot（B16 已有的降级路径）。
这样 E2E 不必模拟内存数值，也不会因为内存不足被准入挡住。

### 3. 走真实登录，不塞 token

前端路由守卫（B12）要求 `auth.isAuthenticated`，所以浏览器必须真的登录。
E2E 让后端启用鉴权（`DATAARK_ADMIN_PASSWORD` 固定值），脚本填表单登录。

**踩到的坑（值得记下来）**：浏览器 space 跨轮复用，`localStorage` 里残留**上一轮后端**的
token。新库上那个 token 无效：守卫先放行 → 接口 401 → 才被踢回登录页。
只判断"当前 URL 是否含 /login"就会错过这一跳。所以脚本**先清 localStorage，再从 /login 走**。
这不是脚本洁癖——真实用户换环境后也会遇到同样的跳转。

### 4. 端口自动避让，且必须互斥

三个服务（后端/stub/前端）都用 `127.0.0.1`。写这个脚本时踩了一个**假故障**：
`pick_port` 在 `$( )` 子 shell 里执行，`USED_PORTS` 的更新丢失，
结果 stub 和后端拿到同一个端口——容器访问 `host.docker.internal` 时打到了**自己**，
平台报「查询集群概览失败：Flink 返回 HTTP 404」。

排查价值：这个错误信息看起来像"stub 没实现 /overview"，实际是端口串了。
所以脚本现在把已分配端口记在父 shell 的全局里，并打印出来。

另外：本机 `18080` 被一个无关的企业服务（`KPKIService`）占用，
脚本不能假设默认端口可用，也不能去杀别人的进程——只能避让。

### 5. 只断言"界面 + 状态机"，并把边界写进脚本注释

脚本结论明确写：**它证明界面与平台状态流转正确，不证明同步功能端到端可用**。
真实 Flink 提交/消费/保存点、真实 Doris 写入，仍属 PRD §8 的未验证项。
不这么写，下一个读的人会把"E2E 全绿"误读成"同步没问题"。

## 交付

| 位置 | 内容 |
|---|---|
| `tests/e2e-browser/run.sh` | 编排：构建 → stub → 后端容器 → 造数 → 前端 → 浏览器；含端口避让、按端口兜底清理、`--no-browser` / `--env-only` / `--keep` |
| `stub-engine/flink-cdc/bin/flink-cdc.sh` | 假 CLI（打印 Job ID + 写状态） |
| `stub-engine/flink-rest.py` | 假 Flink REST（四类端点 + 状态演化） |
| `seed.py` | 登录 + 造数据源/任务（走真实 API，不用浏览器填表单） |
| `http-smoke.sh` | 纯 HTTP 冒烟（把环境问题与浏览器问题分开） |
| `browser-flow.mjs` | ego-browser 脚本：登录 → 启动 → RUNNING → 打开运行弹窗 → 停止 → STOPPED，逐步截图 |

## **E2E 抓到的真缺陷（本任务的主要价值）**

第一次跑通前半段后，脚本卡在"点击停止 → 等已停止"。原因是：

> **运行弹窗根本没有轮询**。`onStop` 之后只 `load()` 一次，那时状态还是 `STOPPING`；
> 平台巡检随后把 run 收敛成 `STOPPED`，但弹窗再也不会刷新——
> 用户看到的是永远"停止中"，必须手动点「刷新列表」才正确。

为什么 125 个组件测试没抓到：它们断言的是"点停止 → 调用了 stopRun 接口"，
而 `load()` 在 mock 下立刻返回预先写好的状态。**"过一会儿才变"这件事，jsdom 里不存在。**

修复：弹窗在存在非终态 run 时每 3 秒静默刷新，收敛后/关闭弹窗/卸载时停止轮询
（`TaskRunsDialog.vue`），并补了一条用假定时器的回归用例。

## 验收

- `bash tests/e2e-browser/run.sh` → 8 条断言通过（登录、列表出现启动按钮、状态变运行中、
  弹窗活跃横幅、B64 切换区块真实渲染、停止按钮、收敛为已停止、关闭后列表不再运行中），
  截图落在 `.work/artifacts/`；
- `bash tests/e2e-browser/run.sh --no-browser` → 纯 HTTP 冒烟（登录 → 提交 → RUNNING → 停止 → STOPPED）；
- `pnpm test` 126 例（新增 B09 轮询回归 1 例）。

## 已知限制

1. **作业是假的**：不覆盖真实提交/消费/保存点/Doris 写入；
2. **不进 CI**：ego-browser 是本机浏览器应用，CI 没有它。要进 CI 需引入 Playwright（新依赖，
   按「版本锁定」原则需单独决策），目前作为**本地门禁**，由 QA 阶段人工触发；这一点如实登记为缺口；
3. **只覆盖运行页主链路**：补数/核对/切换/修复的界面仍只有组件测试（后续可复用同一 harness 扩展）；
4. 依赖 Docker（后端容器）；无 Docker 的机器无法运行；
5. 截图与状态目录不入库（`.gitignore` 忽略 `.work/`），它们是证据而非产物。
