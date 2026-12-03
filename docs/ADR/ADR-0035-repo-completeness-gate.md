# ADR-0035 仓库完整性门禁：未跟踪源码扫描 + 干净克隆构建

- 状态：已采纳（B10）
- 日期：2026-11-25
- 相关：[ADR-0034 文档与契约同步](ADR-0034-doc-and-contract-sync.md)、
  [tests/ci/](../../tests/ci/)、[.github/workflows/ci.yml](../../.github/workflows/ci.yml)

## 背景

T006 交付时发生过一次**静默缺代码**：`.gitignore` 里有一条裸 `run/`（没有前导斜杠），
它会在**任意层级**匹配目录，于是把 Java 包 `backend/dataark-server/src/main/java/.../task/run/`
整包忽略了。后果不是"构建报错"，而是：

- 本地一切正常——文件就在磁盘上，`mvn verify` 通过、测试全绿；
- `git add -A` 静默跳过它们，提交里没有核心实现；
- 只有干净克隆才会暴露：编译失败，或者更糟——编译通过但运行期少类。

当时的 CI 还是空壳（B10 原文），没有任何反馈信号。现在 CI 有了后端/前端 job，
但**「本地构建通过」和「干净克隆能构建」仍然不是同一件事**：
前者看工作区（含未提交/被忽略文件），后者只看提交内容。

因此 B10 要解决的不是"再加一次编译"，而是**把两棵树的差异变成必失败的门禁**。

## 决策

### 1. 两道门禁，脚本化，本地与 CI 同一份

| 门禁 | 脚本 | 拦什么 | 耗时 |
|---|---|---|---|
| 仓库完整性 | `tests/ci/check-repo-completeness.sh` | 只存在于磁盘的源码、`.gitignore` 裸目录规则 | ~1s |
| 干净克隆构建 | `tests/ci/clean-clone-build.sh` | 克隆后完整性 + 后端 verify + 前端 typecheck/test/build | 数分钟 |

本地能跑、CI 也跑**同一份脚本**，避免"CI 里那套和本地那套不是一回事"。

### 2. 判断"是否缺文件"只看 git 索引

用 `git ls-files --others`（未跟踪）与 `git ls-files --others --ignored`（被忽略）取差集，
再按**源码扩展名白名单**与**源码根**过滤。为什么不扫全仓：
`target/`、`node_modules/` 里全是产物，扫了只会淹没信号。

白名单是 java/ts/vue/sql/sh/yml/xml/…——**新增语言要记得加**，这是刻意接受的维护成本
（宁可漏掉一种新语言，也不要把产物告警做成噪音，让门禁被无视）。

### 3. `.gitignore` 规则必须写明深度，且可机械检查

新规则：目录规则的「匹配深度」必须显式——

- `/logs/`：仅仓库根；
- `**/target/`：任意层（**有意**为之）；
- `run/`：**禁止**——它在任意层匹配，但看不出是故意的。

这条能机械判定（行尾 `/` 且去掉斜杠后不含 `/`），所以 `check-repo-completeness.sh`
会逐行审计并指出行号与改法。它正是 T006 那条 `run/` 的**直接对应物**：
如果当时有这条检查，事故不会发生。

### 4. 失败信息必须能直接修

只报"有未跟踪文件"不够，运维/开发还得自己去找是哪条规则。所以：

- 未跟踪 → 说明"尚未 git add"；
- 被忽略 → 打印 `git check-ignore -v` 的命中规则（含 `.gitignore:行号:规则`）；
- 裸规则 → 打印行号并给出两种正确写法。

### 5. 门禁必须做负向验证

实现当天实测三类违规都失败、且信息准确：

| 构造 | 期望 | 实测 |
|---|---|---|
| 新建未跟踪源码 `frontend/src/__completeness_probe__.ts` | 失败并列出 | 通过（列出该文件） |
| 新建被忽略源码 `.../server/secrets/Probe.java` | 失败并给出命中规则 | 通过（`.gitignore:59:**/secrets/`） |
| 追加裸规则 `run/` | 失败并给出行号与改法 | 通过（`.gitignore:68 裸目录规则`） |

**没有负向验证的门禁等于没写**（ADR-0034 §5 同款教训）。

### 6. CI 上加两条：快速前置 + 独立克隆 job

- `backend` job 的**第一步**跑完整性检查（约 1 秒）：比编译失败更早、更直接地指出原因；
- 新增 `clean-clone` job：`git clone` 到 `$RUNNER_TEMP` 后在克隆里构建。
  它验证两件事：仓库**可克隆**、**提交树**可构建。
  与既有 job 有重复构建，但这是 B10 明确要求的证据，代价可接受（20 分钟超时上限）。

## 交付

| 位置 | 内容 |
|---|---|
| `tests/ci/check-repo-completeness.sh` | 未跟踪/被忽略源码扫描 + `.gitignore` 裸规则审计，支持指定目标目录 |
| `tests/ci/clean-clone-build.sh` | 克隆到临时目录 → 完整性 → 后端 verify → 前端 typecheck/test/build，`--skip-*`/`--keep` |
| `.gitignore` | 14 条裸目录规则全部改为显式深度；文件头写明规则与事故背景 |
| `.github/workflows/ci.yml` | backend job 前置完整性门禁；新增 `clean-clone` job |
| `README.md`、`tests/README.md` | 门禁命令、CI 说明、目录树 |
| `docs/DEVELOPMENT-PROGRESS.md` | B10 关闭说明 |

## 验证

- `bash tests/ci/check-repo-completeness.sh`：干净树通过（已跟踪源码计数正常）；
- 三类负向构造均失败且信息准确（见上表）；
- `bash tests/ci/clean-clone-build.sh`：克隆 → 后端 409 例 → 前端 13 文件/103 例 + 构建，全绿；
- 忽略行为未回退：`target/`、`node_modules/`、`dist/`、`/run/`、`/data/` 仍被正确忽略，
  而 `task/run/*.java` 保持可见（这正是 T006 缺的那块）。

## 已知限制

1. **只扫源码扩展名**：二进制资源、图片、`.proto`/`.graphql` 等新类型不在白名单里，
   需要时手动加（宁可窄，不可吵）；
2. **只检测 git 层面的缺失**：全局 `core.excludesFile`、`.git/info/exclude` 造成的忽略
   同样会被报出来（`git check-ignore -v` 会显示真实来源），但报告文案统一写 `.gitignore`；
3. **不检查 Git LFS / 子模块**：当前仓库都没用；
4. `clean-clone` job 与 backend/frontend job 有重复构建，CI 时长增加约一倍；
   若要省时间，可在"只跑一次"的场景手动 `--skip-frontend`；
5. 门禁是**提交后/PR 时**的检查，不装 pre-commit hook——本地想早发现就跑脚本（1 秒）。
