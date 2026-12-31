# ADR-0067：新增「同系蓝」配色族（与琥珀并存，按 `data-palette` 切换）

- 状态：已采纳（2026-12-30）
- 日期：2026-12-30
- 关联：[ADR-0059](ADR-0059-visual-design-system.md)（琥珀视觉体系）、
  [UI-GUIDELINES](../UI-GUIDELINES.md)、
  [家族蓝改造指导](../ui-upgrade/FAMILY-BLUE-STYLE-GUIDE.md)
- 影响面：`base.css` 新增蓝族浅/深两块 token 覆盖与 5 个公共 token；`useTheme` 增加配色族；
  `App.vue` 页头新增切换按钮；登录/SSO 页光晕 token 化。**不改**布局、导航结构、业务逻辑与接口。

## 背景

用户指出：DataArk 目前是橙色暖色（琥珀）为主，而同系列产品平台以淡蓝色为主，要求根据提供的
三张同系列产品截图总结一套改造样式指导，并按指导给平台增加同色系主题。

现有视觉体系（ADR-0059）把琥珀与石墨作为品牌识别；直接替换会丢失既有品牌与大量验收口径。
因此目标是**新增一个可选配色族**，而不是改掉默认品牌。

## 决策

1. **配色族与明暗正交**：主题 = `palette`（`amber` 默认 / `blue`）× `dark`（`html.dark`）。
   蓝族用 `html[data-palette='blue']` 与 `html[data-palette='blue'].dark` 选择器（放在 §1/§2 之后，
   同优先级靠顺序覆盖默认值；深色块优先级更高）。`localStorage` 键 `dataark.palette`，
   `initTheme()` 在挂载前应用；默认琥珀、不跟随系统（避免同团队看到不同品牌色）。
2. **只覆盖 token 与 EP 映射**：蓝族只改 `--da-*` 与 `--el-color-primary*` / `--el-mask-color*`，
   不改布局原语、组件皮肤、导航五项与信息密度（UI-GUIDELINES §7.0 不变量）。
   `--da-*` 只增不改名；`--da-brand-amber` 是历史名，蓝族里改值为家族蓝。
3. **蓝族关键取值**（依据截图采样并按 WCAG AA 调校）：
   - 图形蓝 `#2563eb`、文字蓝 `#1b56c9`、实心主按钮 `#2563eb` + 白字；
   - 冷白纸面 `#f3f6fb`、白卡、发丝线 `#e2e8f0`、次级填充 `#f6f9fd`；
   - 深色底 `#0e1624`、卡片 `#141d2c`、提亮蓝 `#6ea8ff`；
   - 登录品牌面板 `#1e5fd0`→`#1544a0`（浅）/ `#1a3f7a`→`#12305e`（深）。
4. **页面光晕 token 化**：登录/SSO 页原本写死琥珀 `rgba()`，蓝族下会残留橙色。
   新增 `--da-page-glow` / `--da-page-glow-2` / `--da-page-grid` / `--da-panel-glow` / `--da-accent-ring`，
   在琥珀浅/深与蓝族浅/深四套都定义，并登记 `tests/ci/ui-token-baseline.txt`。
5. **切换入口**：页头新增 `data-test="app-palette"` 按钮（色点 + "琥珀/同系蓝"），
   与既有深色切换按钮并列；既有 `data-test="app-theme"` 与文案不变。
6. **深色不回落 EP 蓝**：蓝族深色显式覆盖 `--el-color-primary` 及其 light/dark 系列。
7. **品牌图标随配色族切换（2026-12-30 补充）**：原图标是石墨+琥珀，放在蓝色界面里不适配；
   用户提供了蓝橙同步标志。新增 `frontend/public/brand/dataark-mark-blue.png`（透明 768px）与
   蓝色 favicon 变体（32/64/180/ico），由 `frontend/src/utils/brand.ts` 的 `brandAssetsFor(palette)`
   统一选择：琥珀族继续用原图标，同系蓝用新标志；页头、登录页、SSO 落地页与 favicon 同步切换。
   蓝族托盘 `--da-icon-tile` 改为冷白 `#f8fbff`（浅/深一致），与蓝橙图标协调。

## 对比度实测（蓝族）

`#1b56c9` on 白 6.52:1；`#2f3a4d` on `#f3f6fb` 10.57:1；`#5b6b82` on `#f3f6fb` 5.01:1；
白字 on `#2563eb` 5.17:1；`#8ab8ff` on `#0e1624` 8.96:1；`#93a2b8` on `#0e1624` 6.99:1；
`#c2cee0` on `#0e1624` 11.39:1；`#0b1220` on `#6ea8ff` 7.76:1。全部 ≥ 4.5:1。

## 后果与边界

- **已验证**：`frontend/tests/theme.spec.ts` 6 例（默认/切换/正交/恢复/脏数据/App 按钮）；
  2026-12-30 补充后为 **8 例**（新增品牌资产映射、App 图标随配色族切换、favicon 同步切换）。
  `pnpm typecheck` / `pnpm test`（40 文件 / 363 例）/ `pnpm build` 与 `check-ui-guardrails.sh` 通过；
  真实 Chromium（ego lite）+ Vite dev + 本地桩 API 实测：蓝族浅色 `--el-color-primary=#2563eb`、
  深色 `#6ea8ff`，登录页 `--da-panel-ink-from=#1e5fd0`，1280×800 下功能开关/总览/登录页横向溢出为 0
  （浏览器用桩 API 只证明前端；后端语义由 877 例后端测试覆盖）。
- **未验证**：Firefox/Safari、系统缩放、高对比度模式、打印；未做 12 路由 × 4 组合的逐页人工走查。
- 不复制同系产品的侧栏/药丸布局；不改顶栏五项导航（ADR-0059 决策五继续有效）。
- 参考截图不随仓库分发；指导文档只保留提炼后的色板与规则。
