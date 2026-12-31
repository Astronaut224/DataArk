# DataArk 前端界面规范（UI/UX Guidelines）

- 状态：生效中（2026-12-10 起）
- 适用范围：`frontend/` 全部页面、组件与样式
- 效力：**新增页面、改造页面、修 UI 缺陷都必须遵守**；与本文冲突的旧写法视为待清理技术债
- 决策依据：[ADR-0059](ADR/ADR-0059-visual-design-system.md)（为什么这么定）
- 实景证据：[docs/ui-upgrade/](ui-upgrade/README.md)（生产镜像 + 真实后端截图）

> 一句话原则：**颜色表达语义，层级交给线与留白，动效只用于反馈，品牌只出现在少数几处。**

---

## 0. 本次升级回顾（写规范前先记住这些教训）

### 做了什么

把 0.3.0 之前「逐页长出来」的样式收敛成一套体系：设计 token、Element Plus 变量映射、
布局原语、组件皮肤、深浅主题、品牌资产。8 个一级页面 + 2 个详情/浏览页 + 17 个弹窗与面板改用同一套语言。
**业务逻辑、路由、权限、接口与数据结构零改动**——284 个前端用例在改动前后逐例一致通过，
这是"只动表现层"最硬的证据。

### 结果（可复核）

| 指标 | 升级前 | 升级后 |
|---|---|---|
| 主色 | `#2f6bd8`（蓝，与任何后台模板撞车） | 石墨 `#24282E` + 琥珀 `#AD5508`（取自产品图标） |
| 深色主题品牌 | EP 自带蓝 `#409eff`（与浅色不同源） | 琥珀 `#F0A04B`（同一品牌） |
| favicon | `data:,`（空） | `public/brand/*`（32/64/ico/apple-touch） |
| 页头/卡片头/空态/键值列表 | 各页各写一套 | 原语 `.da-page-head` / `.da-panel` / `.da-empty` / `.da-kv` |
| 正文对比度 | 次要文字 4.3:1（不达 AA） | 5.27:1；暗色 6.0:1 以上 |
| 横向溢出 | 未统一治理 | 12 路由 × 2 视口实测 0 溢出 |

### 走过的弯路（都已修正，写在这里避免重犯）

| # | 现象 | 根因 | 现在的做法 |
|---|---|---|---|
| 1 | 卡片里的表格左右各被切掉 16px | 全局给了 `.el-card__body > .el-table` 负边距"出血"，而概览页又把 body padding 设 0，两个规则叠加超出卡片、被 `overflow:hidden` 裁掉 | **删掉全局负边距**；要贴边就由页面把 `padding` 设 0。全文见 §9 反模式 A2 |
| 2 | 首页趋势图的圆点被拉成椭圆 | `preserveAspectRatio="none"` 让 viewBox 随容器拉伸 | 用 `ResizeObserver` 实测宽度，SVG 与容器 1:1（§10） |
| 3 | 换成两个 dev server 后页面白屏 | 两个 Vite 实例共用 `frontend/node_modules/.vite`，互相触发依赖重优化并 reload | 同一时刻只跑一个 dev server；或给工作副本独立 `cacheDir`（§9 A4） |
| 4 | 对比截图里出现私网 IP | 假接口里编了 `10.0.12.x` | 截图入库前必须脱敏，用不可解析占位域名（§9 A5） |
| 5 | 一度准备把导航改成左侧竖向 | 需求里的「侧边栏」被误当成改造项 | **顶栏五项就是目标形态**，导航结构不改（§7.0） |

---

## 1. 设计语言速览（写样式前先对齐审美）

三种"材料"构成整个界面，不要引入第四种：

| 材料 | 取值 | 用在哪 | 不用在哪 |
|---|---|---|---|
| **暖白纸面** | `--da-bg` `#F5F3EF` | 页面底色 | 不用作卡片/表格底色 |
| **白纸 + 发丝线** | `--da-surface` `#FFF` + `--da-border` `#E5E0D7` | 卡片、面板、表格、弹窗 | 不叠多层阴影造"浮岛" |
| **石墨墨色** | `--da-cta-bg` `#24282E` | 主按钮、标题、图标、头像 | 不用作大面积背景块 |

琥珀是**唯一的彩色品牌色**，且拆成两个角色——这是本规范最容易踩错的一条：

| 角色 | token | 值 | 场景 | 对比度 |
|---|---|---|---|---|
| 图形 | `--da-accent` | `#E7801A` | 状态点、指示条、图表主线、焦点环装饰 | 对白底 **2.8:1**（只够图形，**禁止承载文字**） |
| 文字 | `--da-accent-ink` | `#AD5508` | 链接、页签激活、行内动作 | 对白底 **5.15:1**（过 AA） |

**用量红线**：一屏里琥珀色面积 < 2%。它用来回答"哪里是活的/哪里要我看"，不是用来装饰。

语义色（成功/警告/危险/信息）一律用 `--da-success/warning/danger/info`，
**不要**再写 `--el-color-success` 之类——EP 的语义色已在本文件映射到 `--da-*`，两级引用只会漂移。

### 1.1 配色族（2026-12-30 起，ADR-0067）

主题由**配色族 × 明暗**两个正交维度组成：

| 配色族 | 选择器 | 主色 | 定位 |
|---|---|---|---|
| **琥珀暖色**（默认） | `:root` / `html.dark` | 图形 `#E7801A`、文字 `#AD5508`、深色 `#F0A04B` | 既有品牌，默认不跟随系统 |
| **同系蓝** | `html[data-palette='blue']` / `html[data-palette='blue'].dark` | 图形 `#2563EB`、文字 `#1B56C9`、深色 `#6EA8FF` | 与同系列产品同色系，页头可切换 |

三条规则：

1. **配色族只覆盖 token 与 EP 映射**（`base.css` §2.1）：不改布局原语、组件皮肤、导航五项与信息密度；
   新增颜色一律先加 token，四套（琥珀浅/深、蓝族浅/深）都要给值。`--da-*` 仍只增不改名
   （`--da-brand-amber` 是历史名，蓝族里改值为家族蓝）。
   **品牌图标同样随配色族切换**：琥珀族用 `dataark-mark.png`，同系蓝用
   `dataark-mark-blue.png`（蓝橙同步标志）；favicon 与托盘（`--da-icon-tile`：琥珀暖白 / 蓝族冷白）
   一并跟随，统一由 `frontend/src/utils/brand.ts` 的 `brandAssetsFor(palette)` 选择。
2. **图形色与文字色继续分离**：`--da-accent` 只做图形/指示/图表；链接、页签、焦点文字用 `--da-accent-ink`。
   蓝族实心主按钮用家族蓝 + 白字（5.17:1）；深色翻成提亮蓝 + 深字（7.76:1）。
3. **页面里不得出现按配色族写死的颜色**：光晕/网格/聚焦环已 token 化为
   `--da-page-glow` / `--da-page-glow-2` / `--da-page-grid` / `--da-panel-glow` / `--da-accent-ring`；
   新页面直接引用，不再写 `rgba(231,128,26,…)` 这类琥珀字面量。

改造依据与色板见 [docs/ui-upgrade/FAMILY-BLUE-STYLE-GUIDE.md](ui-upgrade/FAMILY-BLUE-STYLE-GUIDE.md)。

---

## 2. 文件边界：样式该写在哪

| 位置 | 放什么 | 判断标准 |
|---|---|---|
| `frontend/src/styles/base.css` | token、EP 变量映射、EP 组件皮肤、跨页布局原语 | **两个以上页面要用** |
| 组件 `<style scoped>` | 该组件独有的排版：栅格列宽、详情页专属块、图表几何 | **只有一个页面/组件要用** |
| 组件内联 `style` | 仅动态计算值（如进度条 `width: {{pct}}%`） | 数据驱动，无法预先写死 |

三条硬规则：

1. **不新建全局样式文件**。`base.css` 是唯一入口（已在 `main.ts` 引入），多一个入口就多一份漂移；
   由 `tests/ci/check-ui-guardrails.sh` 机检（新增全局 CSS 入口、未加 `scoped` 的组件样式、`src/styles/` 多文件都会失败）。
2. **不写死颜色**。除 token 定义处外，`.vue` 里不得出现写死的颜色：十六进制色字面量由
   `tests/ci/check-ui-guardrails.sh` 机检；渐变/阴影中的 `rgba()` 属判断项。
3. **不在页面里重复皮肤**。按钮、输入框、表格、标签、弹窗长什么样由 `base.css` 决定；
   页面只决定**用哪种语义**（`type="primary"` / `type="danger"` / `link`）。

---

## 3. Token 规范

### 3.1 命名与分级

```
--da-bg / --da-surface / --da-surface-2 / --da-surface-3   表面（由浅到深的填充）
--da-border / --da-border-strong                           线
--da-text-strong / --da-text / --da-text-muted / --da-text-faint   文字四档
--da-accent / --da-accent-ink / --da-accent-soft / --da-accent-line  琥珀四档
--da-success|warning|danger|info  + 同名 -soft              语义
--da-cta-bg / --da-cta-fg …                                 实心主按钮（暗色下翻转）
--da-space-1..7      间距（4px 栅格）
--da-font-2xs..2xl   字号（11/12/13/14/17/20/26）
--da-radius-xs..pill 圆角（4/6/8/10/12/16/999）
--da-shadow-xs..lg   阴影（暖调、低透明度）
--da-dur-fast|dur|dur-slow + --da-ease|ease-out             动效
--da-chart-line|fill|grid|axis                              图表
--da-icon-tile / --da-on-ink-* / --da-panel-ink-*           品牌资产与深底文字（不随主题翻转）
--da-page-glow / --da-page-glow-2 / --da-page-grid          页面背景光晕与网格（随配色族）
--da-panel-glow / --da-accent-ring                          品牌面板光晕 / 输入聚焦外圈
```

### 3.2 三条铁律

1. **只增不改名**。`--da-*` 改名是**静默失效**——引用方不会报错，只会变成透明/无圆角/默认字体，
   只能在浏览器计算样式里发现。要改语义就新增 token，再逐步替换。
   `tests/ci/check-ui-guardrails.sh` 对照 `tests/ci/ui-token-baseline.txt` 机检：基线里的 token 不再被定义即失败。
2. **新增 token 必须两套都给**。`:root`（浅色）与 `html.dark` 各写一次；
   不需要翻转的（如 `--da-icon-tile`）也要在暗色块里显式声明，并注明"刻意不翻转"。
3. **优先用现成的**。要"淡一点的边框"先看 `--da-border-strong` / `--da-accent-line` / `--da-success-soft`，
   不要为一次性需求造 token。token 表变长会降低查表效率。

---

## 4. Element Plus 覆盖规范（最容易翻车的地方）

### 4.1 优先级必须 ≥ (0,2,0)：双类或「父类 + 子类」

EP 的样式同时出现在 `index.css` 与**懒加载 chunk**（`el-table-column-*.css`、`metadata-*.css` 等），
运行时会**后注入**。只写单类 `(0,1,0)` 会与 EP 同优先级，结果取决于加载顺序——
开发态看着对、打包后失效。仓库为此吃过两次亏
（表格密度改造在产物里等于没做；弹窗 `margin-top` 只在 `:root` 改不生效）。

两种合规写法，效果等价：

```css
.el-dialog__header.el-dialog__header { … }   /* 双类 0,2,0 */
.el-alert .el-alert__title { … }             /* 父+子 0,2,0 */
```

> 2026-12-10 校正：`base.css` 初版有 20 余处仍是单类（`.el-dialog__header`、`.el-input__wrapper` 等），
> 已全部改为双类，并实测确认生效（弹窗圆角 12px / 发丝线、header 16×24 内边距与下边线、
> body `overflow:auto`、输入框 8px + inset 阴影）。**新增样式请照此办理，否则会回到"看着生效、打包失效"。**

```css
/* ✅ 0,2,0 > EP 的 0,1,0 */
.el-button.el-button { … }
.el-button--primary.el-button--primary:not(.is-link) { … }
.el-table.el-table--small .el-table__cell { … }
.el-overlay .el-dialog { … }        /* 0,2,0，且 EP 的 overlay 恒定渲染 */

/* ❌ 依赖引入顺序 —— 迟早失效 */
.el-button { … }
```

**不要**靠"`base.css` 最后引入"这个顺序假设。开发态与打包态的注入顺序不同。

### 4.2 优先改变量，其次改选择器

EP 组件的行为大多由 `--el-*` 驱动。能用变量解决的（颜色、圆角、行高、字号），
在 §2 的映射区改变量，不要逐个组件写选择器：

```css
/* ✅ 一处生效 */
:root { --el-border-radius-base: var(--da-radius); }

/* ❌ 每个用到圆角的地方各写一遍 */
.el-input__wrapper, .el-select__wrapper, .el-button { border-radius: 8px; }
```

### 4.3 弹窗：只允许 body 滚动

`.el-overlay .el-dialog` 已经是「上下 6vh 留白 + flex 列 + 仅 body 滚动」的契约。
**新弹窗不得**：写死高度、加 `append-to-body`（有的用例依赖就地渲染）、
把内容塞进 `footer`（footer 会固定，长内容会被压扁）。

---

## 5. 布局原语（页面只用这些零件拼）

| 原语 | 用途 | 关键约束 |
|---|---|---|
| `.da-page-head` | 页头：左「眉标+标题+说明」/ 右操作，底部一条发丝线 | 每页一个；下面紧接一个整块面板时可加 `--plain` 去掉双线 |
| `.da-eyebrow` | 标题上方一行小字（中文 · English） | 全站统一，前置 14px 琥珀刻度 |
| `.da-page-title` + `<h2>` | 标题行（h2 + 计数胶囊 + LiveBadge） | h2 由 `base.css` 定尺寸，页面不要再写 font-size |
| `.da-page-sub` | 标题下一句话说明 | ≤108ch，写"这页能做什么"，不是营销文案 |
| `.da-page-actions` | 右侧操作区 | 主操作在最右，一屏一个 `type="primary"` |
| `.da-count`（`.ok`） | 「共 N 个」这类旁路计数 | 塞进标题行，不单独占一行 |
| `.da-panel` + `__head/__title/__hint/__body/__foot` | 无 `el-card` 场景的面板骨架 | 有 `el-card` 时直接用卡片，不要两套并存 |
| `.da-toolbar` + `__spacer` | 筛选/搜索/批量操作条 | 与表格之间留 `--da-space-2` |
| `.da-metric-grid` + `.da-metric` | KPI 度量卡 | 左侧 3px 状态刻度；`--link` 可点、`--alarm` 异常、`--muted` 未接入 |
| `.da-empty` + `__title/__hint` | 空态 | 必须说明"为什么空"与"怎么才有数据" |
| `.da-kv` | 键值详情（dt/dd） | 详情页/抽屉里的字段清单一律用它，不要手写 `<dl class="detail-kv">` |
| `.da-dot`（`--ok/warn/bad/live`） | 状态点 | **状态色只上点，文字保持正文色** |
| `.da-chip` | 小规格标签（类型、端口、次要属性） | 与 `el-tag` 分工：chip 无状态语义，tag 有 |
| `.da-rule` / `.da-stack` / `.da-row` / `.da-grow` | 分隔线 / 纵向堆叠 / 横向行 / 撑满 | 只做间距与排布，不承载视觉 |
| `.da-num` / `.da-mono` | 等宽数字 / 等宽标识符 | 表格数字列、时间、ID、库表名、SQL 必用 |
| `.da-fill` | 页面吃满视口、表格自己滚 | 列表页根节点用它，避免出现两条滚动条 |

**组合示例（列表页）**：

```vue
<section class="task-page da-fill">
  <header class="da-page-head">
    <div>
      <p class="da-eyebrow">同步任务 · Sync Tasks</p>
      <div class="da-page-title">
        <h2>同步任务</h2>
        <span class="da-count">共 {{ list.length }} 个</span>
      </div>
      <p class="da-page-sub">任务配置以版本形式保存，历史版本只读。</p>
    </div>
    <div class="da-page-actions">
      <el-button @click="refresh">刷新</el-button>
      <el-button type="primary" @click="openCreate">新建任务</el-button>
    </div>
  </header>

  <el-table :data="list">…</el-table>   <!-- 列表页的表格自动带面板外框 -->
</section>
```

---

## 6. 组件状态规范

每个可交互元素都必须有 **default / hover / focus-visible / active / disabled / loading** 六态，
其中 hover 与 focus 的表现由 `base.css` 统一提供，页面不要自己写颜色。

| 状态 | 规范 |
|---|---|
| hover | 背景升一档（`--da-surface-2`）或边框升一档（`--da-border-strong`）；**不做位移抖动**，只允许 1px 上浮用于可点卡片 |
| focus-visible | 2px `--da-accent-ink` 焦点环 + 2px offset；**只在键盘导航出现**，鼠标点击不画 |
| active | 下沉 0.5px 或背景再深一档，给"按下去了"的物理反馈 |
| disabled | 背景 `--da-surface-2`、文字 `--da-text-faint`；**禁止只降低 opacity**（深色下会糊成一片） |
| loading | 按钮用 `:loading`（内置 spinner）；区块用 `v-loading`；**表格自动刷新不得闪骨架屏**，保持旧数据 |
| error | 表单错误用 `el-form-item` 内置；区块级失败用 `el-alert type="error"` + 可重试入口 |

### 6.1 按钮三档语义（不要混用）

| 档位 | 外观 | 什么时候用 |
|---|---|---|
| `type="primary"`（实心石墨） | 深色实心 | **页面级主操作**，一屏最多一个 |
| 默认按钮 | 白底 + 发丝线 | 次要动作：刷新、取消、导出 |
| `link` / `text` | 琥珀文字、无边框 | 表格行内动作，密度高，不制造彩色块 |

`type="danger"` 只用于**不可逆**操作（删除、停止、强制取消），且必须二次确认；
`plain` 变体的危险按钮用于"危险但可恢复"（如停止运行中的作业）。

### 6.2 状态呈现：点 + 文字，不要整行上色

```vue
<!-- ✅ 状态色只在 7px 的点上 -->
<span class="run-state">
  <i class="da-dot da-dot--live" /> <el-tag type="success" effect="plain">运行中</el-tag>
</span>

<!-- ❌ 整行红底或全实心彩色标签：一屏几十行时真正的异常反而看不出 -->
<tr style="background:#fdecea">…</tr>
```

---

## 7. 页面结构规范

### 7.0 导航结构（不变量）

一级入口固定五项：**运行总览 / 同步任务 / 数据源 / Kettle 迁移 / 运维中心**，
位置与顺序固定，运维中心的子页由 `OpsTabs`（子导航条）承担。
**不要新增一级入口，也不要改成侧边栏**——外部书签、文档链接与路由用例都绑定在这套路径上。
确实需要新页面时，挂到已有入口的子页签下，并保留旧地址的 `redirect`。

### 7.1 四种页面骨架

| 类型 | 骨架 | 代表页面 |
|---|---|---|
| **列表页** | `.da-fill` + 页头 + （可选工具条）+ 表格（自动带外框） | 同步任务、数据源、审计日志 |
| **详情页** | 页头（含返回 + 状态标签 + 链路）+ 页签；页签内每块内容用 `.da-panel` | 任务详情 |
| **表单/配置页** | 页头 + 分组面板（`.da-rule` 分组，标题 + 说明 + 控件网格）+ 底部提交条 | 引擎配置、统一登录 |
| **运维页** | 页头 + `OpsTabs` + 若干 `.da-panel`（head 带计数，body flush 放表格） | 运行环境、运行日志、作业恢复 |

### 7.2 页头写法（照抄即可）

```vue
<header class="da-page-head">
  <div>
    <p class="da-eyebrow">中文 · English</p>
    <div class="da-page-title"><h2>页面名</h2><span class="da-count">共 N 个</span></div>
    <p class="da-page-sub">一句话说明这页能做什么、数据从哪来。</p>
  </div>
  <div class="da-page-actions">…</div>
</header>
```

### 7.3 空态与错误态（必须写清"为什么"与"怎么办"）

```vue
<div v-else class="da-empty">
  <p class="da-empty__title">暂无吞吐采样</p>
  <p class="da-empty__hint">作业运行时每 30 秒采样一次，至少两次采样后这里会显示曲线。</p>
</div>
```

- **未接入 ≠ 0**：平台没采集的指标必须显示「未接入」+ 原因，**绝不能填 0**（会让人以为同步停了）。
- 区块加载失败必须给出可执行动作（重试按钮 / 跳转入口），不能只留一句红字。

---

## 8. 信息密度与表格

| 项 | 规范 | 理由 |
|---|---|---|
| 正文字号 | 13px（`--da-font-base`），次要 12px，标题 20px | 12px 正文在 1080p 上过小，14px 一屏少两行 |
| 表格行高 | 30–34px（`size="small"` + `--da-cell-py` 6px） | 一屏多 2–3 行，且不牺牲可读性 |
| 表头 | `--da-surface-2` 底、12px、600、次要色 | 表头是"标签"不是"内容" |
| 斑马纹 | **不用** | 与列分组线互相干扰 |
| 竖线 | **不画** | 横线 + 留白已经足够分隔；竖线让表格像 Excel |
| 数字 | `.da-num`（等宽数字） | 纵向比对不跳列 |
| 标识符 | `.da-mono`（库名、表名、ID、SQL、路径） | 排障时可复制、可对齐 |
| 长文本 | `overflow-wrap: anywhere` + `title` 提示 | 不撑破列，也不静默截断 |
| 操作列 | 行内最多 2 个主操作，其余进「更多」菜单 | 避免一行 6 个彩色链接 |

**禁止双层边界**：卡片里放表格时，要么卡片 body `padding: 0` 让表格贴边，要么让表格自带外框，
不要既给卡片 padding 又给表格加边框（会变成"框里的框"）。

---

## 9. 反模式清单（照抄会复现 bug）

| 编号 | 反模式 | 后果 | 正确做法 |
|---|---|---|---|
| A1 | `.el-button { … }` 单类覆盖 EP | 打包后失效（后注入的 chunk 覆盖） | 双类：`.el-button.el-button` |
| A2 | 给卡片内表格加**负边距**做出血 | 与页面 `padding:0` 叠加后超出卡片，被 `overflow:hidden` **静默裁切** | 页面把 card body `padding` 设 0；不要用负边距 |
| A3 | `preserveAspectRatio="none"` 画折线 | 圆点变椭圆、描边粗细变形 | `ResizeObserver` 实测宽度后 1:1 绘制 |
| A4 | 同时跑两个 Vite dev server 指向同一 `node_modules` | 共用 `.vite` 缓存互相重优化 → 页面白屏/反复 reload | 同一时间只跑一个；或给副本独立 `cacheDir` |
| A5 | 截图里带私网 IP / 真实账号 | 触碰仓库红线（禁止环境信息入库） | 用 `*.internal` 占位域名；账号脱敏；入库前逐张复查 |
| A6 | 重命名 `--da-*` token | 页面静默失效（透明/无圆角），无编译报错 | 只增不改名；新增时两侧（浅/暗）都写 |
| A7 | 在页面里引用 `--el-color-*-light-7` 之类 | 与 `base.css` 的映射产生两级引用，改主题时漂移 | 一律引用 `--da-*` |
| A8 | 未采集的指标显示 0 | 用户以为"同步停止了" | 显示「未接入」+ 原因 |
| A9 | 新弹窗写死高度 / 加 `append-to-body` | 小屏溢出；用例取不到元素 | 交给 `.el-overlay .el-dialog` 的视口契约 |
| A10 | 为了"高级感"减少信息或加大留白 | 一屏少看一半数据 | 密度优先：13px 基准 + 30–34px 行高 |

---

## 10. 图表规范

1. **不引入图表库**。当前需求（24 点内折线、sparkline）用内联 SVG 足够，
   引 echarts/chart.js 会让首屏包体涨几十 KB 而信息量几乎不增加。
2. **必须有坐标系参照**：基线 + 3 条网格刻度；只有一条悬空折线读不出量级。
3. **峰值显示真实最大值**，刻度才用"至少为 1"的缩放值——否则空闲时会出现「峰值 1 行/小时」。
4. **配色只用 `--da-chart-*`**：主线 `--da-chart-line`、面积 `--da-chart-fill`、
   网格 `--da-chart-grid`、轴文字 `--da-chart-axis`。
5. **宽度实测**：`ResizeObserver` → `viewBox` 与元素 1:1，圆点就是圆点。
6. **空态说原因**：没有采样时显示「暂无吞吐采样」+ 采样周期说明，不要画一条平线。
7. **禁止无意义的装饰性图表**：没有真实数据支撑的图形一律不做。

---

## 11. 深色主题与可达性

### 11.1 深色

- 只覆盖 `--da-*` 与少量 `--el-*`（primary 系列、表面、文字、线、表格、遮罩）；
  **必须显式覆盖 `--el-color-primary`**，否则 EP 的暗色块会把它变成自带蓝 `#409eff`：
  默认琥珀族应为 `#f0a04b`，同系蓝族应为 `#6ea8ff`。
- 暗色下主按钮翻成亮面（`--da-cta-bg` 在暗色里是 `#E9EBEE`），否则石墨按钮会融进背景。
  蓝族深色主按钮是提亮蓝 `#6ea8ff` + 深字 `#0b1220`。
- **图标托盘、深底品牌面板不随主题翻转**（`--da-icon-tile` / `--da-on-ink-*`）：
  产品图标是深色图形，只有固定暖白底才能在任何主题下都清晰。

### 11.2 可达性门槛

| 项 | 门槛 | 当前实测 |
|---|---|---|
| 正文对比度 | ≥ 4.5:1 | 9.53:1（`--da-text` on `--da-bg`） |
| 次要文字 | ≥ 4.5:1 | 5.27:1 |
| 主按钮文字 | ≥ 4.5:1 | 主按钮石墨底 + 暖白字 ≈ 13:1 |
| 焦点可见 | 键盘操作必有 2px 焦点环 | 全局 `:focus-visible` |
| 跳转主内容 | 页首必有 skip-link | `App.vue` 已内置 |
| 动效 | 尊重 `prefers-reduced-motion` | `base.css` 已全局收敛 |
| 状态表达 | **不能只靠颜色**（点 + 文字 + 图标） | 状态列均为"点 + 文案" |

---

## 12. 动效规范

| 场景 | 时长 | 曲线 |
|---|---|---|
| hover / focus / 颜色变化 | `--da-dur-fast` 120ms | `--da-ease` |
| 展开/收起、行内状态切换 | `--da-dur` 170ms | `--da-ease` |
| 页面切换、进度条推进 | `--da-dur-slow` 260ms | `--da-ease-out` |

只做四种动效：**颜色/边框过渡、1px 上浮、淡入上移（页面切换）、脉冲（live 点）**。
禁止：弹跳曲线、旋转装饰、视差、超过 300ms 的入场动画。
`prefers-reduced-motion: reduce` 下全部收敛到 0.001ms（`base.css` 已实现，新动效自动受益）。

---

## 13. 品牌资产

| 资产 | 位置 | 用法 |
|---|---|---|
| 琥珀族图标母版 | `frontend/public/brand/dataark-mark.png`（768px，透明，石墨+琥珀） | 琥珀配色族：顶栏 34px、登录页 52/34px、SSO 落地页 44px |
| 同系蓝图标母版 | `frontend/public/brand/dataark-mark-blue.png`（768px，透明，蓝橙同步标志） | 同系蓝配色族；切换配色族时由 `brandAssetsFor(palette)` 自动替换 |
| 琥珀族 favicon | `favicon-32.png` / `favicon-64.png` / `favicon.ico` / `apple-touch-icon.png` | `index.html` 已接；`useTheme.applyPalette` 运行时切换 |
| 同系蓝 favicon | `favicon-32-blue.png` / `favicon-64-blue.png` / `favicon-blue.ico` / `apple-touch-icon-blue.png` | 同系蓝配色族；`syncBrandAssets` 切换 `link[rel=icon]` 与 `apple-touch-icon` |
| 托盘 | `.brand-mark` / `.aside-mark` / `.card-mark` / `.brand-tile`（`--da-icon-tile` + 发丝线 + 内高光） | 琥珀族暖白 `#fdfcf9`，同系蓝冷白 `#f8fbff`（同族内浅/深一致）；图标必须放在托盘里，**不要裸放**在深色背景上 |

**不要在代码里再写文字 Logo**（旧的 `<span class="brand-mark">DA</span>` 已废弃）；
不要把图标内联成 base64（会让 HTML 变大且无法缓存）。

---

## 14. 新增页面/组件检查清单

复制到 PR 描述里逐条打勾：

- [ ] 页头用了 `.da-page-head` + `.da-eyebrow` + `.da-page-title` + `.da-page-sub`
- [ ] 主操作最多一个 `type="primary"`；危险操作有二次确认
- [ ] 表格：`size="small"`、数字列 `.da-num`、标识符 `.da-mono`、无斑马纹/竖线
- [ ] 空态用 `.da-empty` 并说明"为什么空 + 怎么才有数据"
- [ ] 未接入的指标显示「未接入」+ 原因，**没有填 0**
- [ ] 所有颜色/间距/圆角来自 token（`grep` 自查见 §15）
- [ ] 覆盖 EP 的地方优先级 ≥ (0,2,0)：双类或「父类 + 子类」
- [ ] 深色模式手测通过（主色与当前配色族一致：琥珀 `#f0a04b` / 同系蓝 `#6ea8ff`，文字可读）
- [ ] 浅色/深色 × 琥珀/同系蓝四种组合都检查过，配色族不改变导航与信息密度
- [ ] 1280 宽度下无横向滚动、无内容被裁切
- [ ] 键盘 Tab 一遍：焦点环可见，弹窗可 Esc 关闭
- [ ] `data-test` 与既有文案未被改动（若改动，同步改用例并在 PR 说明）
- [ ] `pnpm typecheck` / `pnpm test` / `pnpm build` 全绿

---

## 15. 提交前门禁（命令）

```bash
cd frontend

pnpm typecheck
pnpm test
pnpm build

cd ..

# 界面约束机检（硬编码颜色 / EP 覆盖优先级 / 五项顶部导航 / 全局样式入口 / token 不改名）——与 CI 同一条脚本
bash tests/ci/check-ui-guardrails.sh

# 仓库门禁
bash tests/ci/check-repo-completeness.sh
```

涉及界面改动时**额外**做一次真实浏览器检查（本机无后端时可用临时假接口，但截图不得入库）：

```js
// 布局体检：横向溢出必须为 0
document.documentElement.scrollWidth - document.documentElement.clientWidth
// 深色主色必须是琥珀
// 默认琥珀族应为 #f0a04b；切到同系蓝后应为 #6ea8ff（浅色为 #2563eb）
getComputedStyle(document.documentElement).getPropertyValue('--el-color-primary')
// 弹窗不得超出视口
(() => { const r = document.querySelector('.el-dialog').getBoundingClientRect(); return r.top >= 0 && r.height <= innerHeight })()
```

---

## 16. 与其他文档的关系

| 文档 | 关系 |
|---|---|
| [ADR-0059](ADR/ADR-0059-visual-design-system.md) | **为什么**这样定（决策与取舍、对比度实测、未验证边界） |
| [ADR-0067](ADR/ADR-0067-family-blue-theme.md) | 同系蓝配色族为什么与琥珀并存、如何切换（含对比度实测） |
| [docs/ui-upgrade/FAMILY-BLUE-STYLE-GUIDE.md](ui-upgrade/FAMILY-BLUE-STYLE-GUIDE.md) | 从同系列产品截图提炼的改造指导（色板、原则、验收清单） |
| [docs/ui-upgrade/](ui-upgrade/README.md) | 视觉证据（生产镜像 + 真实后端截图、前后对比） |
| [docs/DEVELOPMENT-PROGRESS.md](DEVELOPMENT-PROGRESS.md) | 开发总标准与进度；本文是它在**界面层**的细化，冲突时以进度文档为准 |
| [docs/ARCHITECTURE.md](ARCHITECTURE.md) | 模块边界与技术基线 |
| `frontend/src/styles/base.css` | **唯一实现**；本文与代码不一致时，先修代码或先改本文，不允许两说 |

**演进方式**：新增约定先改本文（说明原因），再改 `base.css`，最后在组件里落地。
反过来（先写样式再补文档）会导致规范与实现脱节，这正是本轮之前的状态。
