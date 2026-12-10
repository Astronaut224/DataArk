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
        <div v-else-if="filteredTables.length === 0" class="da-empty">
          <p class="da-empty__title">没有匹配的表</p>
          <p class="da-empty__hint">换个关键字，或清空搜索框看全部表。</p>
        </div>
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
        <div v-else-if="!schema" class="da-empty">
          <p class="da-empty__title">请选择左侧的表</p>
          <p class="da-empty__hint">选中后会在这里显示列、索引与建表语句。</p>
        </div>
        <template v-else>
          <div class="schema-head">
            <div>
              <h3 data-test="schema-table-name">{{ schema.table }}</h3>
              <p class="schema-meta">
                <span>{{ schema.database }}</span>
                <span v-if="schema.engine">{{ schema.engine }}</span>
                <span>{{ totalRows }} 列</span>
                <span v-if="schema.tableComment">{{ schema.tableComment }}</span>
              </p>
            </div>
            <el-tag v-if="schema.tableType === 'VIEW'" type="info" size="small" effect="plain">视图</el-tag>
          </div>

          <!-- 截断提示：一条原则性说明，用发丝线上的通知行而不是黄色告警块——它不影响「能不能看」，只影响「看全没看全」 -->
          <p v-if="schema.truncated" class="schema-note">
            <i class="da-dot da-dot--warn" aria-hidden="true" />
            列数超过上限，仅展示前 500 列
          </p>

          <div v-if="schema.keyModel" class="key-model" data-test="schema-key-model">
            <div class="key-model-line">
              <el-tag :type="schema.keyModel.type === 'UNIQUE' ? 'warning' : 'info'" size="small" effect="plain">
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
                    <el-tag :type="row.unique ? 'success' : 'info'" size="small" effect="plain">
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
/*
 * 两栏：左表列表 / 右结构。
 * 原来是「border-right + 16px gap」：竖线落在列表左内边距之外，看起来像把列表切掉了一条边，
 * 而 16px 的 gap 又在竖线右侧多出一段谁也不属于的空白。
 * 改成无 gap + 右内边距 + 竖线，竖线正好落在两栏的分界上。
 */
.schema-layout {
  display: grid;
  grid-template-columns: 296px minmax(0, 1fr);
  gap: 0;
  min-height: 460px;
}

.table-pane {
  min-width: 0;
  padding-right: var(--da-space-4);
  border-right: 1px solid var(--da-border);
}

.schema-pane {
  min-width: 0;
  padding-left: var(--da-space-4);
}

.table-search {
  margin-bottom: var(--da-space-2);
}

.pane-error {
  padding: var(--da-space-3);
  color: var(--da-danger);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

/* 表名是这一屏的主标识：等宽 + 加粗，只到 17px，不与弹窗标题抢层级 */
.schema-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--da-space-3);
  margin-bottom: var(--da-space-2);
}

.schema-head h3 {
  margin: 0;
  overflow-wrap: anywhere;
  color: var(--da-text-strong);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-lg);
  font-weight: var(--da-weight-semibold);
}

.schema-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 0;
  margin: var(--da-space-1) 0 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

/*
 * 分隔符交给 CSS：原来模板里手写「· 」，再叠加 flex 的 8px gap 后，
 * 每个「·」两侧的空隙一宽一窄，读起来像几个人名挂在同一行却分了组。
 */
.schema-meta span + span::before {
  content: '·';
  margin: 0 var(--da-space-2);
  color: var(--da-text-faint);
}

/*
 * Doris Key 模型：原来是一整块浅黄底 + 黄边框，第一眼像「出错了」。
 * 它其实只是模型说明，真正要人注意的只有 UNIQUE 模型覆盖旧值那一条；
 * 改成白底 + 发丝线 + 2px 琥珀竖轨后仍是「被标注的区域」，但不再是告警。
 */
.key-model {
  margin-bottom: var(--da-space-2);
  padding: var(--da-space-2) var(--da-space-3);
  border: 1px solid var(--da-border);
  border-left: 2px solid var(--da-accent);
  border-radius: var(--da-radius-sm);
  background: var(--da-surface);
}

.key-model-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--da-space-2);
  font-size: var(--da-font-base);
}

/* 键列是标识符：等宽，且允许任意位置断行（Doris 的复合键列名常常很长） */
.mono {
  overflow-wrap: anywhere;
  color: var(--da-text);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
}

.distribution {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

/* 覆盖旧值这类「会导致数据看起来不对」的提示用警告色文字，而不是整块底色 */
.key-model-hint {
  margin: var(--da-space-2) 0 0;
  color: var(--da-warning);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

/* 截断说明：一条原则性提示，占一行，不另起一个带边框的告警块 */
.schema-note {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  margin: 0 0 var(--da-space-2);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.index-collapse,
.ddl-collapse {
  margin-top: var(--da-space-2);
}

/* DDL：凹陷底 + 等宽 + 发丝线，与上面的白色表格形成「工具区 / 阅读区」的材质差别 */
.ddl {
  margin: 0;
  padding: var(--da-space-3);
  max-height: 260px;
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

/*
 * 选中表：琥珀浅底 + 左刻度。
 * 原来只染浅底，而 EP 的 highlight-current-row 又叠了一层自己的底色，
 * 两套颜色混在一起，暗色下几乎看不出选中行（2026-12 视觉走查）。
 */
:deep(.el-table__body tr.table-row-active > td.el-table__cell) {
  background: var(--da-accent-soft);
}

:deep(.el-table__body tr.table-row-active > td.el-table__cell:first-child) {
  box-shadow: inset 2px 0 0 var(--da-accent);
}
</style>
