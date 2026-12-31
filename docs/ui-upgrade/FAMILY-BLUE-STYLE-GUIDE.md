# 同系列产品「家族蓝」视觉改造指导（Family Blue Style Guide）

- 日期：2026-12-30
- 适用：`frontend/` 全部页面、组件与样式
- 决策依据：[ADR-0067](../ADR/ADR-0067-family-blue-theme.md)；与 [ADR-0059](../ADR/ADR-0059-visual-design-system.md)、
  [UI-GUIDELINES](../UI-GUIDELINES.md) 配套
- 素材来源：用户提供的三张**同系列产品**截图（智能问数会话页、数据共享平台登录页、数据共享平台运维总览）。
  参考截图只用于提炼设计语言，**不随仓库分发**；截图中的账号、数据源名、环境信息一律不写入任何文件。

> 一句话原则：**借同系产品的「冷白骨架 + 家族蓝」配色，不借它的布局。**
> DataArk 保持五项顶栏 + 运维中心子页签的导航结构（UI-GUIDELINES §7.0），只换颜色族。

---

## 1. 从截图读到的同系设计语言

| 维度 | 截图观察 | 落地到 DataArk |
|---|---|---|
| 骨架 | 白色侧栏 + 白色顶栏 + 冷灰蓝页面底 + 白色卡片 | **保留** DataArk 顶栏五项 + `OpsTabs`；页面底改冷灰蓝、卡片保持纯白 |
| 品牌主色 | 家族蓝：实心按钮、链接、选中条都是蓝，不用暖橙做主色 | 蓝族 `--da-accent` / `--da-cta-bg` 用家族蓝；琥珀仍为默认族 |
| 登录页 | 左侧深蓝网格品牌面板（约 `#1854b4` 主调、径向亮度变化、细网格），右侧纯白表单，蓝色实心主按钮 | DataArk 登录页左品牌面板改为深蓝渐变 + 网格 + 蓝光晕；右侧表单不变 |
| 表面与线 | 页面底 `#f2f4f8` 系冷灰；卡片 `#fff`；发丝线淡蓝灰；表头浅底 | `--da-bg` `#f3f6fb`、`--da-surface` `#fff`、`--da-border` `#e2e8f0`、`--da-surface-2` `#f6f9fd` |
| 激活态 | 侧栏选中为浅蓝药丸 + 左侧 3px 蓝条 | **不照搬药丸/侧栏**：DataArk 继续用下划线激活语言，只把颜色换成蓝族 |
| 信息密度 | KPI 大数字 + 小标签、紧凑表格、8–12px 圆角、克制的阴影 | 沿用现有 token：13px 正文、30–34px 行高、8px 圆角、发丝线优先于阴影 |
| 图表 | 细网格 + 单条主线，强调色只出现在数据线与图例 | 蓝族主线 `#2563eb`；网格/轴用蓝灰；继续手写 SVG（不引图表库） |
| 语义色 | 成功/警告/危险仍是绿/黄/红，不因蓝色主色改成蓝 | 语义色不随配色族变化；状态=点+文字（不只靠颜色） |

---

## 2. 色板：从截图采样到 token 取值

> 截图采样值来自压缩图，仅用于确定色相与明度关系；最终 token 按 WCAG AA 调过对比度。

| 角色 | 截图采样（约） | 蓝族 token 取值 | 说明 |
|---|---|---|---|
| 登录深蓝面板 | `#1854b4`–`#2860b6` | `--da-panel-ink-from #1e5fd0` → `--da-panel-ink-to #1544a0` | 面板渐变起止 |
| 聊天页主按钮 | `#1c50dc`–`#346cec` | `--da-cta-bg #2563eb` | 与家族蓝同色相 |
| 总览页面底 | `#f2f4f8` | `--da-bg #f3f6fb` | 冷白纸面 |
| 卡片 / 侧栏 | `#ffffff` | `--da-surface #ffffff` | 纯白 |
| 选中浅蓝 | 约 `#e8f1ff` | `--da-accent-soft #eaf2ff` | 选中底/表头当前行 |
| 发丝线 | 淡蓝灰 | `--da-border #e2e8f0` | 输入框/卡片/分隔 |
| 主文字 | 深蓝黑 | `--da-text-strong #17233a` / `--da-text #2f3a4d` | 标题/正文 |
| 次要文字 | 蓝灰 | `--da-text-muted #5b6b82` | 说明/表头 |
| 图形蓝 | `#2c7ce4`–`#4c8cfc` | `--da-accent #2563eb` | 指示条/图表/焦点装饰 |
| 文字蓝 | —（按 AA 取深一档） | `--da-accent-ink #1b56c9` | 链接/页签/行内动作 |
| 深色底 / 卡 | — | `--da-bg #0e1624` / `--da-surface #141d2c` | 冷调深夜 |
| 深色强调 | — | `--da-accent #6ea8ff` | 深底提亮蓝 |

---

## 3. 改造原则（10 条，必须遵守）

1. **加配色族，不换品牌**：保留琥珀暖色为默认，新增 `blue` 族；页头按钮切换，写入
   `html[data-palette]` 与 `localStorage`（`dataark.palette`）。明暗（`html.dark`）与配色族**正交**。
2. **只改 token**：蓝族只覆盖 `base.css` 的 `--da-*` 与 `--el-color-primary*` / `--el-mask-color*`；
   不写页面级颜色、不改布局、不改组件皮肤、不改信息密度。`--da-*` **只增不改名**
   （`--da-brand-amber` 是历史名，在蓝族里改值为家族蓝）。
3. **图形色与文字色分离**：`--da-accent` 只做图形/指示/图表（对白底约 5.2:1，够图形不够小字）；
   链接、页签、焦点文字用 `--da-accent-ink`（对白底 6.5:1）。
4. **实心主按钮用家族蓝**：蓝族 `--da-cta-bg #2563eb` + 白字（5.17:1）；深色翻转成 `#6ea8ff` + 深字（7.76:1）。
5. **表面冷白 + 发丝线**：页面底 `#f3f6fb`、卡片 `#fff`、线 `#e2e8f0`；阴影冷调低透明，不叠"浮岛"。
6. **激活态保留既有语言**：不改顶栏五项、不改成侧栏、不引入药丸（UI-GUIDELINES §7.0 是不变量）。
7. **语义色不跟着变蓝**：成功/警告/危险保持绿/黄/红；状态用点+文字，不整行上色。
8. **品牌面板与光晕随族切换**：登录/SSO 页不再写死琥珀 `rgba()`，改用
   `--da-page-glow` / `--da-page-glow-2` / `--da-page-grid` / `--da-panel-glow` / `--da-accent-ring`；
   这些 token 已在 `:root`、`html.dark`、蓝族浅/深四套里都定义。
9. **深色独立成套**：冷调深夜 + 提亮蓝；必须显式覆盖 `--el-color-primary`（及 `-light-3..9/-dark-2`），
   否则 Element Plus 暗色块会回落自带蓝 `#409eff`。
10. **可达性门槛不变**：正文 ≥ 4.5:1、次要文字 ≥ 4.5:1、主按钮文字 ≥ 4.5:1、焦点 2px 环可见、
    状态不只靠颜色、尊重 `prefers-reduced-motion`。

---

## 4. 关键 token 映射（蓝族）

| token | 琥珀浅色（默认） | 蓝族浅色 | 蓝族深色 |
|---|---|---|---|
| `--da-bg` | `#f5f3ef` | `#f3f6fb` | `#0e1624` |
| `--da-surface` | `#ffffff` | `#ffffff` | `#141d2c` |
| `--da-surface-2` | `#faf8f4` | `#f6f9fd` | `#1a2537` |
| `--da-border` | `#e5e0d7` | `#e2e8f0` | `#27344a` |
| `--da-text-strong` | `#1f242a` | `#17233a` | `#e8eef8` |
| `--da-text` | `#3a4048` | `#2f3a4d` | `#c2cee0` |
| `--da-text-muted` | `#5f656e` | `#5b6b82` | `#93a2b8` |
| `--da-accent` | `#e7801a` | `#2563eb` | `#6ea8ff` |
| `--da-accent-ink` | `#ad5508` | `#1b56c9` | `#8ab8ff` |
| `--da-accent-soft` | `#fbf0e3` | `#eaf2ff` | `#172a4a` |
| `--da-cta-bg` | `#24282e` | `#2563eb` | `#6ea8ff` |
| `--da-cta-fg` | `#fbfaf7` | `#ffffff` | `#0b1220` |
| `--da-panel-ink-from/to` | 石墨 `#2f353d`/`#1c2026` | 深蓝 `#1e5fd0`/`#1544a0` | 深蓝 `#1a3f7a`/`#12305e` |
| `--el-color-primary` | `#ad5508` | `#2563eb` | `#6ea8ff` |

新增的公共 token（四套都定义）：

| token | 用途 |
|---|---|
| `--da-page-glow` / `--da-page-glow-2` | 登录页/SSO 页背景径向光晕 |
| `--da-page-grid` | 登录页/SSO 页背景网格线 |
| `--da-panel-glow` | 登录页品牌面板角落光晕 |
| `--da-accent-ring` | 输入框聚焦外圈（`0 0 0 3px`） |

---

## 5. 实施位置（文件级）

| 文件 | 改动 |
|---|---|
| `frontend/src/styles/base.css` | §1 新增 5 个公共 token（琥珀浅/深）；§2.1 新增蓝族浅/深两块（覆盖 `--da-*` 与 EP 映射）；聚焦环改用 `--da-accent-ring` |
| `frontend/src/composables/useTheme.ts` | `palette` 状态、`setPalette`/`togglePalette`、`data-palette` 应用、`dataark.palette` 持久化、`initTheme` 恢复 |
| `frontend/src/App.vue` | 页头新增配色族按钮（`data-test="app-palette"`，色点 + 文案"琥珀/同系蓝"） |
| `frontend/src/views/LoginView.vue` / `SsoLandingView.vue` | 琥珀 `rgba()` 光晕/网格改为 token，随配色族切换 |
| `frontend/src/utils/brand.ts` | `brandAssetsFor(palette)`：琥珀族原图标 / 同系蓝蓝橙同步标志 + favicon 变体 |
| `frontend/public/brand/dataark-mark-blue.png` 等 | 同系蓝专用品牌资产（透明 mark 768px + 32/64/180/ico favicon 变体） |
| `frontend/src/App.vue` / `LoginView.vue` / `SsoLandingView.vue` | 产品标志改为按 palette 绑定 `brandAssetsFor(palette).mark` |
| `frontend/src/composables/useTheme.ts` | `applyPalette` 同步切换 favicon / apple-touch-icon |
| `tests/ci/ui-token-baseline.txt` | 新 token 登记 |
| `frontend/tests/theme.spec.ts` | 默认值/切换/正交/恢复/脏数据/App 按钮/品牌资产映射/favicon 同步 8 例 |

---

## 6. 对比度实测（WCAG 相对亮度，Python 计算）

| 组合 | 对比度 | 门槛 |
|---|---|---|
| 蓝文字 `#1b56c9` on 白 | 6.52:1 | ≥ 4.5 ✅ |
| 正文 `#2f3a4d` on `#f3f6fb` | 10.57:1 | ≥ 4.5 ✅ |
| 次要 `#5b6b82` on `#f3f6fb` | 5.01:1 | ≥ 4.5 ✅ |
| 主按钮白字 on `#2563eb` | 5.17:1 | ≥ 4.5 ✅ |
| 深色链接 `#8ab8ff` on `#0e1624` | 8.96:1 | ≥ 4.5 ✅ |
| 深色次要 `#93a2b8` on `#0e1624` | 6.99:1 | ≥ 4.5 ✅ |
| 深色正文 `#c2cee0` on `#0e1624` | 11.39:1 | ≥ 4.5 ✅ |
| 深色主按钮 `#0b1220` on `#6ea8ff` | 7.76:1 | ≥ 4.5 ✅ |

---

## 7. 验收清单

- [x] `pnpm typecheck` / `pnpm test` / `pnpm build` 全绿（2026-12-30：typecheck 通过；40 个文件 / 363 例通过；build 通过）
- [x] `tests/ci/check-ui-guardrails.sh` 通过（硬编码颜色 / EP 覆盖优先级 / 五项导航 / 唯一全局样式 / token 不改名）
- [x] 蓝族浅色/深色切换即时生效，刷新后保持（`data-palette` + `localStorage`；`theme.spec.ts` 6 例）
- [x] 蓝族浅色 `--el-color-primary = #2563eb`，深色 `= #6ea8ff`，不回落 EP `#409eff`（真实浏览器计算样式实测）
- [x] 1280×800 下 `/ops/features`、`/overview`、`/login` 横向溢出为 0（真实浏览器 + CDP 视口实测）
- [x] 深色与蓝族四种组合下文字可读（对比度表见 §6；浏览器实测琥珀浅/深与蓝族浅/深主色）
- [x] 既有 `data-test` 与文案未被破坏（只新增 `app-palette` 与功能开关页）
- [x] 不把同系产品的侧栏/药丸布局照搬进 DataArk（保持顶栏五项）
- [x] 品牌图标随配色族切换：同系蓝下页头/登录/SSO 使用 `dataark-mark-blue.png`（蓝橙同步标志），favicon 同步；琥珀族仍用原图标（`theme.spec.ts` 8 例覆盖）

---

## 8. 边界与未验证

- 本指导由三张参考截图**提炼**而来，不是同系产品的官方设计规范；色值为采样+调校结果。
- **已验证（2026-12-30，本地真实浏览器）**：真实 Chromium（ego lite）打开 Vite dev 页面，
  登录页、运行总览、运维中心功能开关页切琥珀/同系蓝与浅/深；2036×982 与 1280×800 两种视口，
  上述页面横向溢出均为 0；蓝族浅色计算样式 `--el-color-primary=#2563eb`、`--da-bg=#f3f6fb`、
  `--da-cta-bg=#2563eb`，深色 `#6ea8ff` / `#0e1624`；登录页品牌面板 `--da-panel-ink-from=#1e5fd0`。
  **口径说明**：浏览器验证用本地桩 API（`frontend/tests/e2e/stub-api.mjs`，已补功能开关与
  Flink SQL 能力接口），只证明前端表现；后端开关语义由 877 例后端测试覆盖。截图只留在本机临时目录，
  不随仓库分发。
- 浏览器自检只覆盖 Chrome 内核；Firefox / Safari、系统缩放 125%、高对比度模式与打印样式**未验证**。
- 蓝色族没有做全站 12 路由 × 4 组合的逐页人工走查；自动化门禁覆盖 token/样式规则，关键页面由浏览器检查覆盖。
- 同系产品的组件行为（如侧栏折叠、会话历史、模型切换）不在本次改造范围，不引入新依赖。
