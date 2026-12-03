<script setup lang="ts">
import { computed, defineAsyncComponent, defineComponent, h, onMounted, ref, watch } from 'vue'
import { listTables, readTableSchema } from '@/api/metadata'
import { runReadOnlyQuery } from '@/api/query'
import QueryResultGrid from '@/components/QueryResultGrid.vue'
import { SQL_HISTORY_LIMIT, type QueryResult } from '@/types/query'
import { errorMessage } from '@/utils/feedback'
import { extractTableNames } from '@/utils/sqlSchema'

/**
 * 只读 SQL 控制台。
 *
 * 状态（SQL 文本、结果、错误、历史）全部放在本组件里，并由父页面用 `v-show` 常驻挂载，
 * 因此**切到"结构/数据"再切回来，内容不会丢**——这是用户明确要求的行为。
 *
 * 三条产品选择：
 * 1. **只读**：写语句会被后端守卫拒绝，这里不提供任何"执行更新"的入口；
 * 2. **历史只存浏览器本地**（sessionStorage）：SQL 里可能带业务字面量，不该落平台库；
 * 3. **错误原样展示**（含 SQLState）：把"哪里错了"直接给出来，比只提示"查询失败"有用。
 */
const props = defineProps<{
  datasourceId: string
  /** 当前在左侧选中的表：用于预填一句 SELECT，以及字段补全 */
  table?: string
}>()

/**
 * 编辑器（CodeMirror）走**二级懒加载**：它带着约 400KB 的编辑器内核，
 * 而进这个页面的人多半只想先看数据。只有真的切到 SQL 页签、控制台被挂载时，
 * 才会去下载这一块（ADR-0043 §5）。
 *
 * 加载中的占位交给异步组件自己的 `loadingComponent`：
 * 曾经用「父组件的 ready 标志 + v-if」来做，结果 loader 要等组件渲染才执行、
 * 而组件渲染又要等标志，形成死锁（测试里直接卡到 .cm-editor 永远不出现）。
 */
const EditorLoading = defineComponent({
  name: 'SqlEditorLoading',
  render: () => h('div', { class: 'editor-skeleton', 'data-test': 'sql-editor-loading' }, '编辑器加载中…'),
})

const SqlEditor = defineAsyncComponent({
  loader: () => import('@/components/SqlEditor.vue'),
  loadingComponent: EditorLoading,
  delay: 0,
  timeout: 30000,
})

const HISTORY_KEY = 'dataark.query.history'
/** 自动加载列信息的节流：避免每敲一个字符就去读一次 schema */
const SCHEMA_LOAD_DEBOUNCE_MS = 500

const sql = ref('')
const result = ref<QueryResult | null>(null)
const loading = ref(false)
const error = ref('')
const history = ref<string[]>(readHistory())
const tables = ref<string[]>([])
const columnsByTable = ref<Record<string, string[]>>({})

const canRun = computed(() => sql.value.trim() !== '' && !loading.value)

function readHistory(): string[] {
  try {
    const raw = sessionStorage.getItem(HISTORY_KEY)
    const parsed = raw ? (JSON.parse(raw) as unknown) : []
    return Array.isArray(parsed) ? (parsed as string[]).slice(0, SQL_HISTORY_LIMIT) : []
  } catch {
    return []
  }
}

function pushHistory(statement: string): void {
  const next = [statement, ...history.value.filter((item) => item !== statement)]
    .slice(0, SQL_HISTORY_LIMIT)
  history.value = next
  try {
    sessionStorage.setItem(HISTORY_KEY, JSON.stringify(next))
  } catch {
    // 存储被禁用时忽略：历史只是便利，不是功能正确性的一部分
  }
}

async function execute(): Promise<void> {
  const statement = sql.value.trim()
  if (!statement) {
    return
  }
  loading.value = true
  error.value = ''
  try {
    result.value = await runReadOnlyQuery(props.datasourceId, { sql: statement })
    pushHistory(statement)
  } catch (cause) {
    error.value = errorMessage(cause)
    result.value = null
  } finally {
    loading.value = false
  }
}

function useHistory(statement: string): void {
  sql.value = statement
}

/** 加载某张表的列（已加载过就直接返回，失败不打断补全）。 */
async function loadColumns(table: string): Promise<void> {
  if (!table || columnsByTable.value[table]) {
    return
  }
  try {
    const schema = await readTableSchema(props.datasourceId, table)
    columnsByTable.value = {
      ...columnsByTable.value,
      [table]: (schema.columns ?? []).map((column) => column.name),
    }
  } catch {
    // 读不到列时退化为"只提示表名"，不要因为补全失败挡住查询
  }
}

/** 表列表只取一次：补全需要知道有哪些表。 */
async function loadTables(): Promise<void> {
  try {
    const list = await listTables(props.datasourceId)
    tables.value = list.map((item) => item.name)
  } catch {
    tables.value = []
  }
}

let schemaTimer: ReturnType<typeof setTimeout> | null = null

/** SQL 里出现新的表就补它的列信息（节流 + 上限由 extractTableNames 控制）。 */
function scheduleSchemaLoad(statement: string): void {
  if (schemaTimer) {
    clearTimeout(schemaTimer)
  }
  schemaTimer = setTimeout(() => {
    for (const table of extractTableNames(statement)) {
      void loadColumns(table)
    }
  }, SCHEMA_LOAD_DEBOUNCE_MS)
}

watch(sql, (value) => scheduleSchemaLoad(value))

watch(
  () => props.table,
  (table) => {
    if (table) {
      void loadColumns(table)
      // 只在"用户还没写过东西"时预填，不能覆盖已有内容（切页签不该改用户的 SQL）
      if (sql.value.trim() === '') {
        sql.value = `SELECT * FROM \`${table}\` LIMIT 100`
      }
    }
  },
  { immediate: true },
)

onMounted(async () => {
  await loadTables()
  if (props.table) {
    void loadColumns(props.table)
  }
})
</script>

<template>
  <div class="sql-console">
    <div class="editor">
      <SqlEditor
        v-model="sql"
        :tables="tables"
        :columns-by-table="columnsByTable"
        :default-table="table"
        placeholder="只读查询，例如：SELECT * FROM orders ORDER BY id DESC LIMIT 100    （Ctrl+Enter 执行，输入表名/字段名会提示）"
        @run="execute"
      />
      <div class="editor-actions">
        <el-button type="primary" :disabled="!canRun" :loading="loading" data-test="sql-run" @click="execute">
          执行（Ctrl+Enter）
        </el-button>
        <span class="hint">
          仅支持 SELECT / WITH / SHOW / DESC / EXPLAIN；平台不提供任何写操作
        </span>
      </div>
    </div>

    <el-popover v-if="history.length > 0" placement="bottom-start" :width="520" trigger="click">
      <template #reference>
        <el-button size="small" text data-test="sql-history-open">历史（{{ history.length }}）</el-button>
      </template>
      <div class="history">
        <div
          v-for="(item, index) in history"
          :key="index"
          class="history-item"
          data-test="sql-history-item"
          @click="useHistory(item)"
        >
          {{ item }}
        </div>
      </div>
    </el-popover>

    <el-alert
      v-if="error"
      :title="error"
      type="error"
      show-icon
      :closable="false"
      data-test="sql-error"
    />

    <QueryResultGrid
      :result="result"
      :loading="loading"
      empty-text="语句执行成功，但没有返回数据"
    />
  </div>
</template>

<style scoped>
.sql-console {
  display: flex;
  flex-direction: column;
  gap: 10px;
  height: 100%;
  min-height: 0;
}

.editor {
  display: flex;
  flex-direction: column;
  gap: 8px;
  flex: none;
}

.editor-actions {
  display: flex;
  align-items: center;
  gap: 12px;
}

.hint {
  font-size: 12px;
  color: var(--da-text-muted);
}

.editor-skeleton {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 140px;
  border: 1px dashed var(--el-border-color);
  border-radius: 4px;
  color: var(--da-text-muted);
  font-size: 13px;
}

.history {
  max-height: 320px;
  overflow: auto;
}

.history-item {
  padding: 6px 8px;
  border-radius: 4px;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-all;
  cursor: pointer;
}

.history-item:hover {
  background: var(--el-color-primary-light-9);
}
</style>
