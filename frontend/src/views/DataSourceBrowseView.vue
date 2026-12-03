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
  <section class="browse">
    <el-page-header :content="`数据浏览 · ${datasource?.name ?? datasourceId}`" @back="backToList" />

    <el-alert
      v-if="error"
      :title="error"
      type="error"
      show-icon
      :closable="false"
      data-test="browse-error"
    />

    <el-alert
      type="info"
      show-icon
      :closable="false"
      class="readonly-hint"
    >
      本页为<b>只读</b>：可以看结构、看数据、执行 SELECT/SHOW/DESC/EXPLAIN，
      平台不提供任何写操作（DML/DDL 会被后端拒绝）。每次查询都会记审计。
    </el-alert>

    <div class="layout">
      <aside class="tables">
        <el-input
          v-model="keyword"
          size="small"
          clearable
          placeholder="搜索表名 / 注释"
          data-test="browse-table-search"
        />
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
            <span v-if="table.comment" class="table-comment">{{ table.comment }}</span>
          </div>
          <div v-if="filteredTables.length === 0" class="table-empty">没有匹配的表</div>
        </div>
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
            <div v-if="!selectedTable" class="pane-empty">从左侧选择一张表</div>
            <div v-else v-loading="loadingSchema">
              <div class="schema-head">
                <span class="schema-table">{{ selectedTable }}</span>
                <span class="schema-meta">
                  {{ schema?.database }} · {{ schema?.columns?.length ?? 0 }} 列
                  <template v-if="schema?.keyModel"> · Key 模型 {{ schema.keyModel.type }}</template>
                </span>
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
              <el-button
                v-if="selectedTable"
                size="small"
                data-test="schema-see-data"
                @click="switchTab('data')"
              >
                查看数据
              </el-button>
            </div>
        </div>

        <div v-show="activeTab === 'data'" class="pane" data-test="pane-data">
          <TableDataPanel
            v-if="selectedTable"
            :key="`${datasourceId}:${selectedTable}`"
            :datasource-id="datasourceId"
            :table="selectedTable"
          />
          <div v-else class="pane-empty">从左侧选择一张表</div>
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
  display: flex;
  flex-direction: column;
  gap: var(--da-gap-block);
  /* 外壳已是「视口框 + 单滚动容器」，这里 height:100% 才有确定参照；
     少 min-height:0 的话 flex 子项按内容高度撑开，内部滚动条不会出现，底部会被外壳裁掉 */
  height: 100%;
  min-height: 0;
}

.readonly-hint {
  flex: none;
}

.layout {
  display: flex;
  gap: var(--da-space-3);
  min-height: 0;
  flex: 1;
}

.tables {
  width: 208px;
  flex: none;
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
  min-height: 0;
  border-right: 1px solid var(--da-border);
  padding-right: var(--da-space-3);
}

.table-list {
  overflow: auto;
  flex: 1;
  min-height: 0;
  overscroll-behavior: contain;
}

.table-item {
  padding: var(--da-space-1) var(--da-space-2);
  border-radius: 4px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  line-height: 1.35;
}

.table-item:hover {
  background: var(--el-fill-color-light);
}

.table-item.active {
  background: var(--el-color-primary-light-9);
  color: var(--el-color-primary);
}

.table-name {
  font-size: var(--da-font-base);
  overflow-wrap: anywhere;
}

.table-comment {
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
}

.table-empty {
  padding: var(--da-space-2);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.content {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: var(--da-space-1);
}

/* EP 的页签下边距 15px 在密集页面上纯占位 */
.content :deep(.el-tabs__header) {
  margin-bottom: var(--da-space-2);
}

.pane {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.pane-empty {
  padding: var(--da-space-5);
  text-align: center;
  color: var(--da-text-muted);
  font-size: var(--da-font-base);
}

.schema-head {
  display: flex;
  align-items: baseline;
  gap: var(--da-space-2);
  margin-bottom: var(--da-space-2);
  flex-wrap: wrap;
}

.schema-table {
  font-size: 15px;
  font-weight: 600;
}

.schema-meta {
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
}

.ddl {
  margin-top: var(--da-space-2);
  padding: var(--da-space-2);
  background: var(--el-fill-color-light);
  border-radius: 6px;
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  overflow: auto;
  max-height: 240px;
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
    padding-right: 0;
    padding-bottom: var(--da-space-2);
  }
}
</style>
