<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { listTables, readTableSchema } from '@/api/metadata'
import { errorMessage } from '@/utils/feedback'
import {
  KEY_MODEL_HINTS,
  type ColumnInfo,
  type TableInfo,
  type TableSchema,
} from '@/types/metadata'
import type { DataSource } from '@/types/datasource'

const props = defineProps<{
  modelValue: boolean
  datasource: DataSource | null
}>()

const emit = defineEmits<{
  (event: 'update:modelValue', value: boolean): void
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const tables = ref<TableInfo[]>([])
const tablesLoading = ref(false)
const tablesError = ref('')

const selectedTable = ref('')
const schema = ref<TableSchema | null>(null)
const schemaLoading = ref(false)
const schemaError = ref('')

const filteredKeyword = ref('')

const filteredTables = computed(() => {
  const keyword = filteredKeyword.value.trim().toLowerCase()
  if (!keyword) {
    return tables.value
  }
  return tables.value.filter(
    (table) =>
      table.name.toLowerCase().includes(keyword) || (table.comment ?? '').toLowerCase().includes(keyword),
  )
})

const keyModelHint = computed(() => {
  const type = schema.value?.keyModel?.type
  return type ? (KEY_MODEL_HINTS[type] ?? '') : ''
})

const totalRows = computed(() => {
  const value = schema.value?.columns.length ?? 0
  return value
})

async function loadTables(): Promise<void> {
  const datasource = props.datasource
  if (!datasource) {
    return
  }
  tablesLoading.value = true
  tablesError.value = ''
  schema.value = null
  selectedTable.value = ''
  try {
    tables.value = await listTables(datasource.id)
    // 优先选中普通表：视图通常不是用户查看结构的第一目标
    const first =
      filteredTables.value.find((table) => table.type !== 'VIEW') ?? filteredTables.value[0]
    if (first) {
      await selectTable(first.name)
    }
  } catch (error) {
    tables.value = []
    tablesError.value = errorMessage(error, '读取表列表失败')
  } finally {
    tablesLoading.value = false
  }
}

async function selectTable(tableName: string): Promise<void> {
  const datasource = props.datasource
  if (!datasource) {
    return
  }
  selectedTable.value = tableName
  schemaLoading.value = true
  schemaError.value = ''
  try {
    schema.value = await readTableSchema(datasource.id, tableName)
  } catch (error) {
    schema.value = null
    schemaError.value = errorMessage(error, '读取表结构失败')
  } finally {
    schemaLoading.value = false
  }
}

function rowClassName({ row }: { row: TableInfo }): string {
  return row.name === selectedTable.value ? 'table-row-active' : ''
}

function nullableText(column: ColumnInfo): string {
  return column.nullable ? '可空' : 'NOT NULL'
}

function defaultValueText(column: ColumnInfo): string {
  return column.defaultValue ?? '—'
}

watch(
  () => [props.modelValue, props.datasource?.id] as const,
  ([open]) => {
    if (open) {
      filteredKeyword.value = ''
      void loadTables()
    }
  },
  { immediate: true },
)
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="datasource ? `表结构 · ${datasource.name}` : '表结构'"
    width="min(1080px, 94vw)"
    top="6vh"
    class="schema-dialog"
    data-test="schema-dialog"
  >
    <div class="schema-layout">
      <aside class="table-pane">
        <el-input
          v-model="filteredKeyword"
          size="small"
          placeholder="搜索表名 / 注释"
          clearable
          class="table-search"
          data-test="schema-search"
        />
        <div v-if="tablesError" class="pane-error" data-test="schema-tables-error">{{ tablesError }}</div>
        <el-skeleton v-else-if="tablesLoading" :rows="6" animated />
        <el-empty v-else-if="filteredTables.length === 0" description="没有匹配的表" :image-size="60" />
        <el-table
          v-else
          :data="filteredTables"
          size="small"
          height="420"
          highlight-current-row
          :row-class-name="rowClassName"
          data-test="schema-tables"
          @row-click="(row: TableInfo) => selectTable(row.name)"
        >
          <el-table-column prop="name" label="表名" show-overflow-tooltip />
          <el-table-column label="类型" width="86">
            <template #default="{ row }">{{ row.type === 'VIEW' ? '视图' : '表' }}</template>
          </el-table-column>
        </el-table>
      </aside>

      <section class="schema-pane">
        <div v-if="schemaError" data-test="schema-error">
          <el-alert type="error" :closable="false" show-icon title="读取表结构失败" :description="schemaError" />
        </div>
        <el-skeleton v-else-if="schemaLoading" :rows="6" animated />
        <el-empty v-else-if="!schema" description="请选择左侧的表" :image-size="70" />
        <template v-else>
          <div class="schema-head">
            <div>
              <h3 data-test="schema-table-name">{{ schema.table }}</h3>
              <p class="schema-meta">
                <span>{{ schema.database }}</span>
                <span v-if="schema.engine">· {{ schema.engine }}</span>
                <span>{{ totalRows }} 列</span>
                <span v-if="schema.tableComment">· {{ schema.tableComment }}</span>
              </p>
            </div>
            <el-tag v-if="schema.tableType === 'VIEW'" type="info" size="small">视图</el-tag>
          </div>

          <el-alert
            v-if="schema.truncated"
            type="warning"
            :closable="false"
            show-icon
            title="列数超过上限，仅展示前 500 列"
            class="truncated-alert"
          />

          <div v-if="schema.keyModel" class="key-model" data-test="schema-key-model">
            <div class="key-model-line">
              <el-tag :type="schema.keyModel.type === 'UNIQUE' ? 'warning' : 'info'" size="small">
                {{ schema.keyModel.type }} KEY
              </el-tag>
              <span class="mono">{{ schema.keyModel.keyColumns.join(', ') || '—' }}</span>
              <span v-if="schema.keyModel.distributionColumns.length" class="distribution">
                分桶：{{ schema.keyModel.distributionColumns.join(', ') }}
                <template v-if="schema.keyModel.buckets"> · {{ schema.keyModel.buckets }} buckets</template>
              </span>
              <span v-if="schema.keyModel.replicationNum" class="distribution">
                副本：{{ schema.keyModel.replicationNum }}
              </span>
            </div>
            <p v-if="keyModelHint" class="key-model-hint">{{ keyModelHint }}</p>
          </div>

          <el-table :data="schema.columns" size="small" height="330" data-test="schema-columns">
            <el-table-column prop="position" label="#" width="50" />
            <el-table-column prop="name" label="列名" min-width="150" />
            <el-table-column prop="dataType" label="类型" min-width="150" />
            <el-table-column label="空" width="90">
              <template #default="{ row }">{{ nullableText(row as ColumnInfo) }}</template>
            </el-table-column>
            <el-table-column label="默认值" min-width="110" show-overflow-tooltip>
              <template #default="{ row }">{{ defaultValueText(row as ColumnInfo) }}</template>
            </el-table-column>
            <el-table-column prop="columnKey" label="键" width="70" />
            <el-table-column prop="comment" label="注释" min-width="150" show-overflow-tooltip />
          </el-table>

          <el-collapse v-if="schema.indexes.length" class="index-collapse">
            <el-collapse-item :title="`索引（${schema.indexes.length}）`" name="indexes">
              <el-table :data="schema.indexes" size="small" data-test="schema-indexes">
                <el-table-column prop="name" label="索引名" min-width="140" />
                <el-table-column label="唯一" width="80">
                  <template #default="{ row }">
                    <el-tag :type="row.unique ? 'success' : 'info'" size="small">
                      {{ row.unique ? '唯一' : '普通' }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="列" min-width="220">
                  <template #default="{ row }">{{ row.columns.join(', ') }}</template>
                </el-table-column>
              </el-table>
            </el-collapse-item>
          </el-collapse>

          <el-collapse v-if="schema.ddl" class="ddl-collapse">
            <el-collapse-item title="建表语句（DDL）" name="ddl">
              <pre class="ddl" data-test="schema-ddl">{{ schema.ddl }}</pre>
            </el-collapse-item>
          </el-collapse>
        </template>
      </section>
    </div>

    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.schema-layout {
  display: grid;
  grid-template-columns: 300px 1fr;
  gap: 16px;
  min-height: 460px;
}

.table-pane {
  border-right: 1px solid var(--da-border);
  padding-right: 12px;
}

.table-search {
  margin-bottom: 10px;
}

.pane-error {
  padding: 12px;
  font-size: 13px;
  color: var(--el-color-danger);
}

.schema-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 10px;
}

.schema-head h3 {
  margin: 0;
  font-size: 16px;
  color: var(--da-text-strong);
}

.schema-meta {
  margin: 4px 0 0;
  display: flex;
  gap: 8px;
  font-size: 12px;
  color: var(--da-text-muted);
}

.key-model {
  padding: 10px 12px;
  margin-bottom: 10px;
  border-radius: 8px;
  background: var(--el-color-warning-light-9);
  border: 1px solid var(--el-color-warning-light-7);
}

.key-model-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  font-size: 13px;
}

.key-model-hint {
  margin: 8px 0 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--el-color-warning-dark-2);
}

.distribution {
  font-size: 12px;
  color: var(--da-text-muted);
}

.mono {
  font-family: 'JetBrains Mono', 'Cascadia Code', Consolas, monospace;
  font-size: 12px;
}

.truncated-alert {
  margin-bottom: 10px;
}

.index-collapse,
.ddl-collapse {
  margin-top: 10px;
}

.ddl {
  margin: 0;
  padding: 10px;
  max-height: 260px;
  overflow: auto;
  border-radius: 6px;
  background: var(--el-fill-color-light);
  font-size: 12px;
  line-height: 1.5;
}

:deep(.table-row-active) {
  background: var(--el-color-primary-light-9);
}
</style>
