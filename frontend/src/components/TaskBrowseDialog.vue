<script setup lang="ts">
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import type { DataSource } from '@/types/datasource'
import type { TableRouteSpec, SyncTask, TaskDatasourceRef } from '@/types/task'

/**
 * 任务数据入口（弹窗）。
 *
 * 为什么不直接跳：一个任务通常同步多张表，而且"看数据"要先决定看**源**还是**目标**——
 * 这两侧往往不在同一个数据源里。直接跳一个默认值，用户还得自己再找一遍。
 *
 * 这里只做导航：真正的浏览/查询在独立页面里（ADR-0042/0043），弹窗不重复实现表格。
 */
const props = defineProps<{
  modelValue: boolean
  task: SyncTask | null
  datasources: DataSource[]
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
}>()

const router = useRouter()

interface Row {
  /** 展示用的表名（去掉库名前缀） */
  label: string
  sourceTable: string
  sinkTable: string
}

const rows = computed<Row[]>(() =>
  (props.task?.tables ?? []).map((table: TableRouteSpec) => ({
    label: bareName(table.sinkTable || table.sourceTable),
    sourceTable: bareName(table.sourceTable),
    sinkTable: bareName(table.sinkTable),
  })),
)

// 优先用数据源列表里的完整记录（要 name 展示）；列表未加载时退回任务里的引用
const sourceDatasource = computed<DataSource | TaskDatasourceRef | null>(() => {
  const ref = props.task?.source ?? null
  if (!ref) {
    return null
  }
  return props.datasources.find((item) => item.id === ref.id) ?? ref
})
const sinkDatasource = computed<DataSource | TaskDatasourceRef | null>(() => {
  const ref = props.task?.sink ?? null
  if (!ref) {
    return null
  }
  return props.datasources.find((item) => item.id === ref.id) ?? ref
})

/** 去掉 `db.table` 的库名前缀：浏览页的查询参数只要表名（库由数据源决定）。 */
function bareName(qualified: string): string {
  const dot = qualified.indexOf('.')
  return dot < 0 ? qualified : qualified.slice(dot + 1)
}

function open(datasource: { id: string } | null, table: string): void {
  if (!datasource || !table) {
    return
  }
  emit('update:modelValue', false)
  void router.push({
    name: 'datasource-browse',
    params: { id: datasource.id },
    query: { table, tab: 'data' },
  })
}

function close(): void {
  emit('update:modelValue', false)
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    title="查看任务数据"
    width="min(720px, 94vw)"
    data-test="task-browse-dialog"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <!--
      说明块：源/目标两个词用琥珀强调。原来整段是灰色小字，
      而"源表看的是同步前、目标表看的是已落库"正是用户点错侧的唯一原因。
    -->
    <div class="browse-tip">
      只读浏览：<b>源表</b>看的是同步前的数据，<b>目标表</b>看的是已落库的数据。
      页面上也可以写只读 SQL 自查。
    </div>

    <el-table :data="rows" size="small" class="browse-table" data-test="task-browse-table">
      <el-table-column label="表" min-width="180">
        <template #default="{ row }">
          <span class="table-name">{{ row.label }}</span>
        </template>
      </el-table-column>
      <el-table-column label="源" min-width="200">
        <template #default="{ row }">
          <el-button
            link
            type="primary"
            :disabled="!sourceDatasource"
            :data-test="`task-browse-source-${row.label}`"
            @click="open(sourceDatasource, row.sourceTable)"
          >
            {{ sourceDatasource ? `查看 ${sourceDatasource.name}` : '未配置源数据源' }}
          </el-button>
        </template>
      </el-table-column>
      <el-table-column label="目标" min-width="200">
        <template #default="{ row }">
          <el-button
            link
            type="primary"
            :disabled="!sinkDatasource"
            :data-test="`task-browse-sink-${row.label}`"
            @click="open(sinkDatasource, row.sinkTable)"
          >
            {{ sinkDatasource ? `查看 ${sinkDatasource.name}` : '未配置目标数据源' }}
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <div v-if="rows.length === 0" class="da-empty">
      <p class="da-empty__title">该任务还没有配置同步表</p>
    </div>

    <template #footer>
      <el-button data-test="task-browse-close" @click="close">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.browse-tip {
  margin-bottom: var(--da-space-3);
  padding: 7px var(--da-space-3);
  border-left: 2px solid var(--da-accent);
  border-radius: 0 var(--da-radius-xs) var(--da-radius-xs) 0;
  background: var(--da-surface-2);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.browse-tip b {
  color: var(--da-text-strong);
  font-weight: var(--da-weight-semibold);
}

/* 表名是标识符，用等宽字才和"按钮文案"这种自然语言区分得开 */
.browse-table.browse-table {
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  overflow: hidden;
}

.table-name {
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  color: var(--da-text-strong);
}
</style>
