<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { getDataSource } from '@/api/datasources'
import { listTables, readTableSchema } from '@/api/metadata'
import SqlConsolePanel from '@/components/SqlConsolePanel.vue'
import TableDataPanel from '@/components/TableDataPanel.vue'
import type { DataSource } from '@/types/datasource'
import type { TableInfo, TableSchema } from '@/types/metadata'
import { errorMessage } from '@/utils/feedback'

/**
 * 数据源浏览页（ADR-0042）：结构 / 数据 / 只读 SQL。
 *
 * 为什么做成一个独立页面而不是又一个弹窗：看数据是"翻着看"的活，
 * 弹窗里塞表格+分页+编辑器会让人不断在小窗里滚动；独立路由还能直接分享链接。
 *
 * 支持 `?table=` 与 `?tab=` 预选：从「同步任务」点进来时直接落到该任务的那张表，
 * 不用先在一堆表里找。参数只是初始定位，之后用户怎么点都行（不回写 URL）。
 *
 * 安全边界写在界面上：本页只读，写语句会被后端拒绝。用户不该靠"试一下"才能知道这一点。
 */
const route = useRoute()
const router = useRouter()

const datasourceId = computed(() => String(route.params.id ?? ''))
const datasource = ref<DataSource | null>(null)
const tables = ref<TableInfo[]>([])
const keyword = ref('')
const selectedTable = ref<string>('')
const activeTab = ref<'schema' | 'data' | 'sql'>(
  ((): 'schema' | 'data' | 'sql' => {
    const tab = String(route.query?.tab ?? '')
    return tab === 'schema' || tab === 'sql' ? tab : 'data'
  })(),
)

/**
 * SQL 控制台**首次点开页签才挂载**。
 *
 * 浏览页本身已经是懒加载路由，但编辑器（CodeMirror）还有约 400KB。
 * 进这个页面的人多数是先看数据，所以再加一层：没点过 SQL 页签就不挂载控制台，
 * 也就不会去下载编辑器。点过之后用 v-show 常驻，保证 SQL 与结果在切页签时保留。
 */
const sqlTabVisited = ref(activeTab.value === 'sql')
watch(activeTab, (tab) => {
  if (tab === 'sql') {
    sqlTabVisited.value = true
  }
})

const loadingTables = ref(false)
const loadingSchema = ref(false)
const schema = ref<TableSchema | null>(null)
const error = ref('')

const filteredTables = computed(() => {
  const text = keyword.value.trim().toLowerCase()
  if (!text) {
    return tables.value
  }
  return tables.value.filter(
    (table) =>
      table.name.toLowerCase().includes(text) ||
      (table.comment ?? '').toLowerCase().includes(text),
  )
})

async function loadDatasource(): Promise<void> {
  loadingTables.value = true
  error.value = ''
  try {
    datasource.value = await getDataSource(datasourceId.value)
    tables.value = await listTables(datasourceId.value)
    // URL 指定了表就优先用它（且必须是该数据源真实存在的表，不信任外部输入）
    const wanted = String(route.query?.table ?? '').trim()
    const fromQuery = tables.value.find((item) => item.name === wanted)
    const target = fromQuery?.name ?? (selectedTable.value || tables.value[0]?.name || '')
    if (target) {
      await selectTable(target)
    }
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    loadingTables.value = false
  }
}

async function selectTable(table: string): Promise<void> {
  selectedTable.value = table
  schema.value = null
  loadingSchema.value = true
  try {
    schema.value = await readTableSchema(datasourceId.value, table)
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    loadingSchema.value = false
  }
}

function switchTab(tab: 'schema' | 'data' | 'sql'): void {
  activeTab.value = tab
}

function backToList(): void {
  void router.push({ name: 'datasources' })
}

watch(datasourceId, () => {
  selectedTable.value = ''
  void loadDatasource()
})

watch(
  () => route.query?.table,
  (next) => {
    const wanted = String(next ?? '').trim()
    if (wanted && wanted !== selectedTable.value && tables.value.some((item) => item.name === wanted)) {
      void selectTable(wanted)
    }
  },
)

onMounted(loadDatasource)
</script>

<template>
  <section class="browse da-fill">
    <header class="da-page-head">
      <div class="head-text">
        <p class="da-eyebrow">数据浏览 · Data Browser</p>
        <div class="title-row">
          <!-- 返回按钮替代原来的 el-page-header：那个组件自带 40px 高度和独立标题排版，
               与页头挤在一起会出现「两个标题行」，且它的面包屑文案与眉标重复 -->
          <el-button class="head-back" text data-test="browse-back" @click="backToList">← 返回</el-button>
          <h2>{{ datasource?.name ?? datasourceId }}</h2>
          <!-- 地址放在标题行：从任务页带表名跳进来时，第一件要确认的就是「这是哪个库」 -->
          <span v-if="datasource" class="da-chip da-mono">{{ datasource.host }}:{{ datasource.port }}</span>
        </div>
        <!-- 只读边界原来是一条通栏 info 提示条，占掉 44px 高度却只说一句话；折进说明文字后同样的信息不丢，页头也不再被切成两段 -->
        <p class="da-page-sub">
          本页为<b>只读</b>：可以看结构、看数据、执行 SELECT / SHOW / DESC / EXPLAIN，
          平台不提供任何写操作（DML / DDL 会被后端拒绝）；每次查询都会记审计。
        </p>
      </div>
    </header>

    <el-alert
      v-if="error"
      :title="error"
      type="error"
      show-icon
      :closable="false"
      class="notice"
      data-test="browse-error"
    />

    <div class="layout">
      <aside class="tables">
        <div class="tables-head">
          <el-input
            v-model="keyword"
            size="small"
            clearable
            placeholder="搜索表名 / 注释"
            data-test="browse-table-search"
          />
        </div>
        <div v-loading="loadingTables" class="table-list">
          <div
            v-for="table in filteredTables"
            :key="table.name"
            class="table-item"
            :class="{ active: table.name === selectedTable }"
            :data-test="`browse-table-${table.name}`"
            @click="selectTable(table.name)"
          >
            <span class="table-name">{{ table.name }}</span>
            <span v-if="table.comment" class="table-comment" :title="table.comment">{{ table.comment }}</span>
          </div>
          <div v-if="filteredTables.length === 0" class="da-empty table-empty">
            <p class="da-empty__title">没有匹配的表</p>
            <p class="da-empty__hint">换个关键字，或清空搜索框看全部表。</p>
          </div>
        </div>
        <!-- 底部计数：横向只有 236px，搜索后「还剩几张」比逐个数的成本低 -->
        <div class="tables-foot">共 {{ filteredTables.length }} 张表</div>
      </aside>

      <main class="content">
        <el-tabs v-model="activeTab" class="tabs">
          <el-tab-pane label="结构" name="schema" />
          <el-tab-pane label="数据" name="data" />
          <el-tab-pane label="SQL" name="sql" />
        </el-tabs>

        <!--
          三个页签都常驻挂载、只切显隐（v-show）：
          用 v-if 的话切走就销毁，SQL 文本/查询结果/数据页的分页位置都会丢，
          而"切去看一眼结构再切回来"正是这个页面最常见的用法。
        -->
        <div v-show="activeTab === 'schema'" class="pane" data-test="pane-schema">
          <div v-if="!selectedTable" class="da-empty">
            <p class="da-empty__title">还没有选中表</p>
            <p class="da-empty__hint">从左侧表列表选一张表，查看它的列、默认值与建表语句。</p>
          </div>
          <div v-else v-loading="loadingSchema" class="schema-block">
            <div class="schema-head">
              <div class="schema-id">
                <span class="schema-table">{{ selectedTable }}</span>
                <span class="schema-meta">
                  {{ schema?.database }} · {{ schema?.columns?.length ?? 0 }} 列
                  <template v-if="schema?.keyModel"> · Key 模型 {{ schema.keyModel.type }}</template>
                </span>
              </div>
              <!-- 「查看数据」从结构块底部挪到标题行右侧：原来它吊在 DDL 之后，表长一点就滚出视口，用户找不到 -->
              <el-button size="small" data-test="schema-see-data" @click="switchTab('data')">
                查看数据
              </el-button>
            </div>
            <el-table :data="schema?.columns ?? []" border size="small" data-test="schema-table">
              <el-table-column type="index" label="#" width="56" align="right" />
              <el-table-column prop="name" label="列名" min-width="160" />
              <el-table-column prop="dataType" label="类型" min-width="150" />
              <el-table-column label="空" width="90">
                <template #default="{ row }">{{ row.nullable ? 'NULL' : 'NOT NULL' }}</template>
              </el-table-column>
              <el-table-column prop="columnKey" label="键" width="80" />
              <el-table-column prop="defaultValue" label="默认值" min-width="120" />
              <el-table-column prop="comment" label="注释" min-width="140" />
            </el-table>
            <pre v-if="schema?.ddl" class="ddl" data-test="schema-ddl">{{ schema.ddl }}</pre>
          </div>
        </div>

        <div v-show="activeTab === 'data'" class="pane" data-test="pane-data">
          <TableDataPanel
            v-if="selectedTable"
            :key="`${datasourceId}:${selectedTable}`"
            :datasource-id="datasourceId"
            :table="selectedTable"
          />
          <div v-else class="da-empty">
            <p class="da-empty__title">还没有选中表</p>
            <p class="da-empty__hint">从左侧表列表选一张表，这里会按页展示它的数据。</p>
          </div>
        </div>

        <div v-show="activeTab === 'sql'" class="pane" data-test="pane-sql">
          <SqlConsolePanel
            v-if="sqlTabVisited"
            :key="datasourceId"
            :datasource-id="datasourceId"
            :table="selectedTable"
          />
        </div>
      </main>
    </div>
  </section>
</template>

<style scoped>
.browse {
  /* 内边距由外壳统一提供：原来 app-main 24 + 本页 24 = 48px 双层留白 */
  padding: 0;
}

.head-text {
  min-width: 0;
}

.title-row {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

/* 返回按钮与标题同级但明显更弱：它是导航，不是页面主操作 */
.head-back {
  margin-right: var(--da-space-1);
  color: var(--da-text-muted);
  font-weight: var(--da-weight-medium);
}

/* 标题行里的地址 chip：等宽 + 次要色；11px 的等宽在 1x 屏上偏小，抬到 12px */
.title-row .da-mono {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.notice {
  flex: none;
}

/*
 * 两栏（表列表 | 内容）合成一张「纸」：
 * 原来左栏只有一条 border-right、右栏直接铺在暖白底上，两边看上去是两块无关的内容；
 * 外面加一层发丝线框后，左右属于同一个工作台这件事才成立。
 */
.layout {
  display: flex;
  flex: 1;
  min-height: 0;
  overflow: hidden;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-lg);
  background: var(--da-surface);
  box-shadow: var(--da-shadow-xs);
}

/*
 * 左栏用次级表面（--da-surface-2）而不是白色：
 * 白色的列表行与右侧白色表格会连成一片，选中项必须靠色块才能被看见；
 * 换成浅一档的底之后，选中行回到白纸、只留一道琥珀竖线，层次不再依赖填充色。
 */
.tables {
  display: flex;
  flex: none;
  flex-direction: column;
  width: 236px;
  min-height: 0;
  border-right: 1px solid var(--da-border);
  background: var(--da-surface-2);
}

.tables-head {
  flex: none;
  padding: var(--da-space-2) var(--da-space-3);
  border-bottom: 1px solid var(--da-border);
}

.table-list {
  flex: 1;
  min-height: 0;
  overflow: auto;
  overscroll-behavior: contain;
}

/*
 * 列表行：发丝线分隔 + 左侧 2px 竖轨。
 * 原来选中态是一整块琥珀浅底圆角 pill，扫一列表名时视线被色块反复打断；
 * 竖轨只占 2px，却能在纵向滚动时始终指出「你停在哪一行」。
 */
.table-item {
  display: flex;
  flex-direction: column;
  gap: 1px;
  /* 左内边距扣掉 2px 竖轨：列表左缘与上方搜索框对齐，不会差出两条像素 */
  padding: 5px calc(var(--da-space-3) - 2px) 5px var(--da-space-3);
  border-bottom: 1px solid var(--da-border);
  border-left: 2px solid transparent;
  line-height: 1.35;
  cursor: pointer;
  transition: background-color var(--da-dur-fast) var(--da-ease),
    border-color var(--da-dur-fast) var(--da-ease);
}

.table-item:last-child {
  border-bottom: none;
}

/* 只给未选中的行 hover 反馈：选中行有琥珀竖轨，再变色会显得「刚被点掉」 */
.table-item:not(.active):hover {
  background: var(--da-surface-3);
}

.table-item.active {
  border-left-color: var(--da-accent);
  background: var(--da-surface);
}

/* 暗色下「更亮」才是「更前」：surface 比 surface-2 深，选中行会看起来凹下去，改用 surface-3 */
:global(html.dark) .table-item.active {
  background: var(--da-surface-3);
}

/* 表名是标识符：等宽字体让 order_summary 与 orders_summary 这类近似名一眼可辨 */
.table-name {
  font-family: var(--da-font-mono);
  font-size: var(--da-font-base);
  color: var(--da-text);
  overflow-wrap: anywhere;
}

.table-item.active .table-name {
  font-weight: var(--da-weight-medium);
  color: var(--da-text-strong);
}

.table-comment {
  overflow: hidden;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  white-space: nowrap;
  text-overflow: ellipsis;
}

.table-item.active .table-comment {
  color: var(--da-text-muted);
}

.tables-foot {
  flex: none;
  padding: 6px var(--da-space-3);
  border-top: 1px solid var(--da-border);
  color: var(--da-text-faint);
  font-size: var(--da-font-2xs);
  font-variant-numeric: tabular-nums;
}

.table-empty {
  min-height: 120px;
}

.content {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
}

/*
 * 页签条与右栏内容左对齐：页签自带 14px 内边距，这里补到与下方表格同一基线。
 * 不再覆盖 .el-tabs__header 的下边距（base.css 已给 12px），
 * 之前的 8px 覆盖让页签和内容贴在一起，看起来像表格标题的一部分。
 */
.tabs {
  flex: none;
  padding: 0 var(--da-space-4);
}

.pane {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
  overflow: auto;
  padding: 0 var(--da-space-4) var(--da-space-4);
}

/*
 * 空态与两个常驻面板都要吃满内容区高度：
 * 否则「还没选表」只在顶部留一条 116px 的提示，下面一大片白纸看起来像加载失败；
 * 而数据/控制台面板高度不确定时，内部表格的 sticky 表头与分页条会各自算错位置。
 */
.pane > .da-empty {
  flex: 1;
  justify-content: center;
}

.pane > .data-panel,
.pane > .sql-console {
  flex: 1;
  min-height: 0;
}

.schema-block {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
}

.schema-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--da-space-3);
  flex-wrap: wrap;
}

.schema-id {
  display: flex;
  align-items: baseline;
  gap: var(--da-space-2);
  flex-wrap: wrap;
  min-width: 0;
}

/* 表名是这一屏的主标识：等宽 + 加粗，但只到 14px，不与页标题抢层级 */
.schema-table {
  font-family: var(--da-font-mono);
  font-size: var(--da-font-md);
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
  overflow-wrap: anywhere;
}

.schema-meta {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  font-variant-numeric: tabular-nums;
}

/*
 * DDL 是「工具区」而不是正文：凹陷底色 + 发丝线 + 等宽字体，
 * 与周围的白色表格形成一层明确的材质差别，眼睛不必读字就能知道「这里是原样文本」。
 */
.ddl {
  margin: 0;
  padding: var(--da-space-3);
  max-height: 240px;
  overflow: auto;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-sm);
  background: var(--da-bg-sunken);
  color: var(--da-text);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
  tab-size: 4;
}

@media (max-width: 900px) {
  .layout {
    flex-direction: column;
  }

  .tables {
    width: 100%;
    max-height: 200px;
    border-right: none;
    border-bottom: 1px solid var(--da-border);
  }
}
</style>
