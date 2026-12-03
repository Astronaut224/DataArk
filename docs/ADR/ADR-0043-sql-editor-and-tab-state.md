# ADR-0043 SQL 编辑器选型与页签状态保留

- 状态：已采纳
- 日期：2026-11-30
- 相关：[ADR-0042 只读查询](ADR-0042-readonly-sql-console.md)（本 ADR 是其前端实现细化）

## 背景

ADR-0042 落地时，SQL 页用的是原生 `textarea`，考虑是「不增加包体积」。上线试用后用户提了两条问题：

1. **切走再切回来，SQL 和结果都没了**——页签用 `v-if` 切换，组件被销毁重建。
   而「切到结构看一眼字段名，再切回 SQL 继续写」正是这个页面最常见的用法，等于每次都要重写；
2. **只有输入框，没有补全**——用户明确要「像 DBeaver/Navicat 那样有语法高亮、表名和字段提示」。

## 决策

### 1. 页签用 `v-show` 常驻挂载，而不是 `v-if`

三个面板（结构/数据/SQL）都挂载、只切显隐。这样 SQL 文本、查询结果、数据页的分页位置都能保留。

代价与取舍：
- 页面一进来就会挂载三块（多一次表列表请求 + 一次 CodeMirror 初始化）。可接受：
  这些请求本来就只发一次，而且比"用户每次切回来重写 SQL"便宜得多；
- 不用 `KeepAlive`：它解决的是"路由级组件缓存"，这里是同页内的兄弟面板，`v-show` 更直接，
  也不需要处理 activated/deactivated 生命周期。

### 2. 编辑器换成 CodeMirror 6 + `@codemirror/lang-sql`

| 方案 | 结论 |
|---|---|
| textarea + 自己算光标做弹层 | 做不出语法高亮；光标/选区/换行的坐标换算极易错，补全弹层定位会飘 |
| Monaco | 体验最好但体积 ~2MB，为一个 SQL 框引入编辑器全家桶不成比例 |
| **CodeMirror 6**（采纳） | `lang-sql` **原生支持 schema 感知补全**（表名、`表.` 后的列名、关键字），体积约为 Monaco 的 1/6，且路由本就是懒加载 |

依赖按仓库惯例**精确锁版本**：`codemirror 6.0.2`、`@codemirror/lang-sql 6.9.1`、
`@codemirror/{autocomplete,commands,language,state,view}` 各自固定版本。

### 3. 补全要有"默认表"，否则字段提示是哑的

`lang-sql` 只在知道**当前默认表**时才会在 `SELECT user_` 这种未限定列名上下文里提示字段；
不给 `defaultTable` 时只会弹关键字（实测：输入 `user_` 只出现 `USER_RESOURCES` 之类），
用户会以为补全坏了。因此把左侧当前选中的表作为 `defaultTable` 传进编辑器。

列信息按需加载：选中表立即加载；SQL 里出现新的 `FROM/JOIN` 表时**节流 500ms** 后加载，
且最多为 3 张表预加载（`MAX_AUTO_LOADED_TABLES`），避免一条长 SQL 把库问穿。

### 4. schema 变化热替换，不重建编辑器

表/列/默认表变化时用 CodeMirror 的 `Compartment` 重配语言扩展，
不重建 `EditorState`——否则用户的光标位置与撤销历史会丢。

### 5. 编辑器二级懒加载，控制台首次点开页签才挂载

路由懒加载只解决了"不进这个页面就不下载"，但浏览页的用户多数先看数据。
所以再加一层：

1. 浏览页里给 SQL 页签加 `sqlTabVisited` 标志：**第一次点开才挂载控制台**，
   之后用 `v-show` 常驻（保住状态）；
2. 控制台内部用 `defineAsyncComponent` 加载 CodeMirror，使其成为独立 chunk。

实测（Vite 产物）：数据浏览页 chunk 从 **406.9 kB → 44.3 kB**，CodeMirror 独立成
**363.9 kB** 的 `SqlEditor-*.js`；浏览器 resource timing 确认：进浏览页时该 chunk
**没有**被请求，点开 SQL 页签后才加载。

踩过的坑：最初用"父组件 ready 标志 + `v-if`"做占位，结果 loader 要等组件渲染才执行、
而组件渲染又要等标志，形成死锁（编辑器永远出不来）。改用异步组件自带的 `loadingComponent`。

### 6. 「同步任务」也能进数据浏览

任务列表每行加「数据」入口，弹窗按表列出**源 / 目标**两侧（它们通常是不同数据源），
点击后跳到 `/datasources/{id}/browse?table=X&tab=data`。

浏览页支持 `?table=` / `?tab=` 预选，且**校验该表确实存在**——参数不合法就退回第一张表，
不信任外部输入。不用"直接跳一个默认值"，是因为一个任务常同步多张表，
默认跳哪张都是错的。

## 后果

- 浏览页 chunk **44.3 kB**（gzip 16.0），CodeMirror 独立 **363.9 kB** 且只在点开 SQL 页签时加载；
  主入口不变（266.1 kB / 100.45 gzip）；
- 补全依赖元数据接口：读取失败时退化为「只提示表名/关键字」，不阻塞查询；
- 历史仍只存 sessionStorage（SQL 可能含业务字面量，不落平台库）；
- 编辑器与页签行为都有测试覆盖，且**验证过测试能抓到回归**：
  把 `v-show` 改回 `v-if`、把 `el-tabs` 改回不接 `update:model-value`，对应用例都会失败。

## 验收

- `tests/sql-schema.spec.ts`（8）：FROM/JOIN 表名提取（含 `schema.table`、反引号、子查询、上限）与命名空间构建；
- `tests/sql-editor.spec.ts`（5）：真实 CodeMirror 挂载、外部改值同步、schema 变化不重建编辑器、Ctrl+Enter、readonly 不执行；
- `tests/datasource-browse.spec.ts`（19）：控制台预填/不覆盖用户输入/执行/错误/空语句/自动加载列、
  **切走再切回后 SQL 与结果仍在**、`?table=` 预选与非法参数退回、未点页签不加载编辑器；
- `tests/task-list.spec.ts`（新增 2）：任务行「数据」打开弹窗列出两侧数据源；
  点源表跳到 `/datasources/ds_mysql/browse?table=orders&tab=data`；
- 真实浏览器（本机全栈）：`SELECT id, user_name, amount FROM orders ORDER BY id DESC` 执行得 8 行，
  切到"结构"再切回，文本与 8 行结果均保留；输入 `user_` 提示 `user_name`，`FROM ord` 提示 `orders`。
