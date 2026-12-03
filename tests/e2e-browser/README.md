# 浏览器 E2E（B09）

真实浏览器 + 真实后端的任务运行页端到端验证。设计见 [ADR-0038](../../docs/ADR/ADR-0038-browser-e2e.md)。

```bash
bash tests/e2e-browser/run.sh              # 全量：起环境 + 跑浏览器脚本
bash tests/e2e-browser/run.sh --no-browser # 只起环境并做 HTTP 冒烟（排查用）
bash tests/e2e-browser/run.sh --env-only   # 只起环境并保留进程（单独调浏览器脚本）
bash tests/e2e-browser/run.sh --keep       # 跑完保留容器与进程
bash tests/e2e-browser/run.sh --skip-build # 复用已构建的 jar
```

## 它验证什么

`登录 → 任务列表 → 启动 → RUNNING → 运行弹窗 → 停止 → STOPPED → 三页零轮询`，共 **13 条断言**，逐步截图。

| 断言组 | 覆盖内容 | 依据 |
|---|---|---|
| 主链路（1–9） | 登录、启动、状态 RUNNING、停止、**不点刷新**在 8 秒内自动收敛为 STOPPED、关闭弹窗后列表自动回到「未运行」 | B09 / [ADR-0038](../../docs/ADR/ADR-0038-browser-e2e.md) |
| R1（7–8） | 收敛耗时断言 ≤8000ms；且运行弹窗出现「自动刷新中」标记，证明是轮询在跑而非偶然加载 | V0.4 / [ADR-0053](../../docs/ADR/ADR-0053-adaptive-auto-refresh.md) |
| R6（10–13） | 审计日志、Kettle 迁移、数据浏览/SQL 控制台各**静置 35 秒**（大于任何轮询间隔），`/api` 请求增量必须为 0 | V0.4 §4.3「维持手动」 |

**它不验证什么**：真实 Flink 提交/消费/保存点、真实 Doris 写入——作业是 stub 出来的。
结论是「界面与平台状态流转正确」，**不是**「同步功能端到端通过」。
真实的引擎行为属于 PRD §8 的未验证项（AE14 / AF15 / B14 / B34）。

> **踩过的坑（脚本失效过三次，都是界面或环境改版引起）**：
> 1. 运行弹窗没有轮询 → 界面永远停在「停止中」（B09 修）；
> 2. V0.3.0 动作收敛（ADR-0048）把「运行记录」移进行内「更多」菜单后，脚本仍直接点
>    `task-runs-<id>`，于是拿到 0 个元素。**改版后必须同步改这个脚本，否则 E2E 是假红。**
> 3. **`STUB_STATE_DIR` 不能传 MSYS 路径**（B66）。Python 是原生 Windows 程序，MSYS 只转换
>    命令行参数、**不转换环境变量**：传 `/d/workspace/...` 会被解释成「当前盘符根下的
>    `d\workspace\...`」，于是 stub REST 与容器里写的状态目录不是同一个，`/jobs/{id}` 永远 404，
>    平台把 RUNNING 判成 LOST。必须用 `cygpath -m` 转成 `D:/...`。
>    **这个坑潜伏很久**：旧流程在第一次巡检（2 秒）前就点了停止，靠时序侥幸通过——
>    所以"E2E 绿"也可能只是跑得快。
>
> 由此得到的纪律：**任何"读一次 DOM 就断言"的写法都要改成有界等待**（`waitForSelector` /
> `waitForFunction`）。真实网络与真实 Flink 下，表格先渲染、数据后到是常态。

## 为什么后端跑在容器里

平台用 `ProcessBuilder` 直接执行 `bin/flink-cdc.sh`，Windows 无法执行 `.sh`。
放到 Linux 容器（`eclipse-temurin:21-jre`，本地已有镜像）最接近真实部署，
而且**不需要在生产代码里加"假引擎"开关**——那种测试后门一旦误开，
平台会"假装提交成功"，是最危险的一类假象。

## 端口

脚本自动选空闲端口并保证互斥，启动时打印实际值：

```
[E2E] 端口：后端 18081 / stub 18082 / 前端 5173
```

本机 `18080` 常年被一个无关企业服务占用，属正常情况，脚本会绕开。
**不要**为了跑 E2E 去杀别人的进程。

## 目录

| 文件 | 作用 |
|---|---|
| `run.sh` | 编排：构建 → 假引擎 → 后端容器 → 造数 → 前端 dev → 浏览器 |
| `remote-verify.sh` | **对已部署的远端实例**做 R1/R6 验收（不构建、不动服务器文件） |
| `remote-inventory.mjs` | 远端只读发现：登录 + 任务清单 + 截图，用于先确认"操作哪个任务" |
| `remote-task-info.mjs` | 远端只读体检：启动模式（会不会重跑全量）、引擎容量、最近运行 |
| `r7-measure.sh` | **R7 实测**：自动刷新 vs 人工点击的 Flink REST 调用量比（含多标签页两种相位） |
| `stub-engine/flink-cdc/bin/flink-cdc.sh` | 假 CDC CLI：打印 `Job ID: <32hex>` 并写状态 |
| `stub-engine/flink-rest.py` | 假 Flink REST：`/overview`、`/taskmanagers`、`/jobs/{id}`、`/jobs/{id}/stop`、保存点、取消 |
| `seed.py` | 登录 + 造数据源/任务（走真实 API） |
| `http-smoke.sh` | 纯 HTTP 冒烟（把环境问题与浏览器问题分开） |
| `browser-flow.mjs` | ego-browser 脚本（占位符由 `run.sh` 注入） |

## R7：自动刷新会不会打爆 Flink REST

```bash
bash tests/e2e-browser/r7-measure.sh          # A 10 分钟 / B 3 分钟 / C 2 分钟 / D 2 分钟
bash tests/e2e-browser/r7-measure.sh --minutes 1 --baseline-minutes 1 --concurrent-minutes 1 --staggered-minutes 1
```

**量的是容量查询**（`GET /overview` + `GET /taskmanagers`）——自动刷新唯一会放大的调用，
也是唯一被 3 秒合并缓存保护的地方。状态采集（`/jobs/...`）按路径过滤掉，
否则 E2E 里 2 秒一轮的巡检会把信号淹掉。探针是 stub 的 `/__stats`（按路径计数、jobId 归一化）。

| 阶段 | 内容 | 为什么要测 |
|---|---|---|
| A | 单标签页自动刷新（15 秒，10 分钟） | 主指标 |
| B | 人工点击刷新（30 秒，3 分钟） | 基线（"勤快的运维"节奏） |
| C | 3 个标签页**同相位**并发 | 检验合并缓存能把并发收敛成一次 |
| D | 3 个标签页**错开 5 秒** | 真实抖动下缓存基本不命中，还原最坏情况 |

> 后端用**生产同款 30 秒巡检**（不是 E2E 的 2 秒），否则背景采集噪声会盖过结论。
> 比值按**每分钟调用量**算——间隔不同，绝对条数不可比。

## 远端实例验收（remote-verify.sh）

本机 `run.sh` 验的是"隔离环境里的新构建"。要验**已经在跑的部署**（例如跨网环境
`<server-ip>:18098`），用 `remote-verify.sh`：

```bash
# 1) 只读发现：登录 + 拉任务清单，不做任何变更
bash tests/e2e-browser/remote-verify.sh \
     --web http://<server-ip>:18098 \
     --password-file tests/e2e-browser/.work/server-admin.txt

# 2) 确认任务后，完整跑 R1 + R6（会启动并停止一次，写审计）
bash tests/e2e-browser/remote-verify.sh \
     --web http://<server-ip>:18098 \
     --password-file tests/e2e-browser/.work/server-admin.txt \
     --task task_xxxxxxxx
```

口令放 `.work/server-admin.txt`（已 gitignore），不走命令行、不进 shell 历史，脚本也不打印。
截图落在 `.work/artifacts-remote/`。

> **前提**：目标实例必须是含 V0.4 至少的构建。旧构建的产物里没有 `dataAsOf`、
> 也没有「自动刷新中」标记，R1 必然失败——先确认部署已更新，再验，别把"版本没更新"
> 误读成"功能坏了"。
>
> **保护**：脚本在启动前会检查该行是否已有活跃运行（只看到「停止」按钮即视为在跑），
> 直接报错退出，避免误停别人正在同步的任务。


产物在 `.work/`（已 gitignore）：`logs/` 是各服务日志，`artifacts/` 是截图，`data/` 是临时 SQLite。

## 已知限制

1. 作业是假的（见上）；
2. **未进 CI**：ego-browser 是本机浏览器应用，CI 跑不了；要进 CI 需引入 Playwright（新依赖决策）；
3. 只覆盖运行页主链路；补数/核对/切换/修复界面目前只有组件测试；
4. 依赖 Docker；无 Docker 的机器跑不了；
5. 浏览器 space 会跨轮复用，脚本启动前会清 localStorage（否则会残留上一轮后端的 token）。

## 常见问题

| 现象 | 原因 |
|---|---|
| `ERR_CONNECTION_REFUSED` | 前端 dev server 没起来或端口变了，看 `[E2E] 端口` 那行与 `.work/logs/web.log` |
| `Flink 返回 HTTP 404` | stub 端口与后端端口串了（脚本已保证互斥，出现即为 bug） |
| 卡在「等已停止」60s | 后端巡检没跑或 stub 没收到 `POST /jobs/{id}/stop`，看 `.work/logs/stub.log` 与容器日志 |
| 登录后又被踢回 `/login` | 残留了旧 token（脚本已先清 localStorage） |
