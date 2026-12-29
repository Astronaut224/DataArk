<script setup lang="ts">
import { onMounted, ref } from 'vue'
import {
  deleteFlinkSqlTask,
  getFlinkSqlTask,
  isFlinkSqlDisabled,
  listFlinkSqlTasks,
} from '@/api/flinkSql'
import FlinkSqlTaskDetailDialog from '@/components/FlinkSqlTaskDetailDialog.vue'
import FlinkSqlTaskEditorDialog from '@/components/FlinkSqlTaskEditorDialog.vue'
import FlinkSqlRunsDialog from '@/components/FlinkSqlRunsDialog.vue'
import FlinkSqlVersionsDialog from '@/components/FlinkSqlVersionsDialog.vue'
import { confirmDanger, errorMessage, notifyError, notifySuccess } from '@/utils/feedback'
import type { DataSource } from '@/types/datasource'
import type { FlinkSqlTask, FlinkSqlTaskVersion } from '@/types/flinkSql'

const props = defineProps<{
  datasources: DataSource[]
}>()

const tasks = ref<FlinkSqlTask[]>([])
const loading = ref(false)
const error = ref('')

const editorVisible = ref(false)
const editorTask = ref<FlinkSqlTask | null>(null)
const editorSourceVersion = ref<number | null>(null)

const detailVisible = ref(false)
const detailTask = ref<FlinkSqlTask | null>(null)
const detailLoadingId = ref('')

const versionsVisible = ref(false)
const versionsTask = ref<FlinkSqlTask | null>(null)

const runsVisible = ref(false)
const runsTask = ref<FlinkSqlTask | null>(null)

const deletingId = ref('')

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    tasks.value = await listFlinkSqlTasks()
  } catch (e) {
    tasks.value = []
    error.value = isFlinkSqlDisabled(e)
      ? 'Flink SQL 流式任务功能未启用（dataark.flink-sql.enabled=false）。'
      : `读取 Flink SQL 任务失败：${errorMessage(e)}`
  } finally {
    loading.value = false
  }
}

function openCreate(): void {
  editorTask.value = null
  editorSourceVersion.value = null
  editorVisible.value = true
}

function openEdit(task: FlinkSqlTask): void {
  editorTask.value = task
  editorSourceVersion.value = null
  editorVisible.value = true
}

async function openDetail(task: FlinkSqlTask): Promise<void> {
  detailLoadingId.value = task.id
  try {
    detailTask.value = await getFlinkSqlTask(task.id)
    detailVisible.value = true
  } catch (e) {
    notifyError(`读取任务详情失败：${errorMessage(e)}`)
  } finally {
    detailLoadingId.value = ''
  }
}

function openVersions(task: FlinkSqlTask): void {
  versionsTask.value = task
  versionsVisible.value = true
}

function openRuns(task: FlinkSqlTask): void {
  runsTask.value = task
  runsVisible.value = true
}

function openFromVersion(version: FlinkSqlTaskVersion): void {
  const task = versionsTask.value
  if (!task) return
  versionsVisible.value = false
  // 以历史版本的 spec 预填编辑器；保存仍是该任务的 PUT，会生成新版本，绝不改写历史。
  editorTask.value = { ...task, spec: version.spec }
  editorSourceVersion.value = version.version
  editorVisible.value = true
}

async function handleSaved(): Promise<void> {
  await load()
}

async function handleDelete(task: FlinkSqlTask): Promise<void> {
  const confirmed = await confirmDanger(
    `确定删除 Flink SQL 任务「${task.name}」吗？删除后其不可变版本也会一并清理；存在活跃运行时将拒绝删除。`,
    '删除 Flink SQL 任务',
  )
  if (!confirmed) return
  deletingId.value = task.id
  try {
    await deleteFlinkSqlTask(task.id)
    notifySuccess(`已删除 Flink SQL 任务「${task.name}」`)
    await load()
  } catch (e) {
    notifyError(isFlinkSqlDisabled(e)
      ? 'Flink SQL 流式任务功能未启用（dataark.flink-sql.enabled=false）。'
      : `删除失败：${errorMessage(e)}`)
  } finally {
    deletingId.value = ''
  }
}

function targetTable(task: FlinkSqlTask): string {
  return task.spec.sinkTable.includes('.')
    ? task.spec.sinkTable
    : `${task.spec.sinkDatabase}.${task.spec.sinkTable}`
}

function formatTime(value: string): string {
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN', { hour12: false })
}

onMounted(() => {
  void load()
})
</script>

<template>
  <section class="flink-sql-tasks" data-test="flink-sql-tasks-panel">
    <header class="da-page-head">
      <div class="head-text">
        <p class="da-eyebrow">Flink SQL 流式 · Streaming SQL</p>
        <div class="title-row">
          <h2>Flink SQL 流式任务</h2>
          <span class="da-count" data-test="flink-sql-task-count">共 {{ tasks.length }} 个</span>
        </div>
        <p class="da-page-sub">
          独立任务模型与不可变版本：修改产生新版本，历史版本只读；保存前必须通过静态校验与 L4 离线编译。
          启动使用保存版本并申请专属集群，停止即取消（不生成保存点）。
        </p>
      </div>
      <div class="da-page-actions">
        <el-button :loading="loading" data-test="flink-sql-task-refresh" @click="load">
          刷新
        </el-button>
        <el-button type="primary" data-test="flink-sql-task-new" @click="openCreate">
          新建任务
        </el-button>
      </div>
    </header>

    <el-alert
      v-if="error"
      type="error"
      :closable="false"
      show-icon
      :title="error"
      data-test="flink-sql-task-list-error"
    />

    <el-card class="table-panel" shadow="never">
      <el-table
        v-loading="loading"
        :data="tasks"
        row-key="id"
        empty-text="暂无 Flink SQL 流式任务"
        data-test="flink-sql-task-table"
      >
        <el-table-column label="任务" min-width="220">
          <template #default="{ row }">
            <div class="task-name">{{ row.name }}</div>
            <div v-if="row.description" class="task-desc" :title="row.description">
              {{ row.description }}
            </div>
          </template>
        </el-table-column>
        <el-table-column label="目标表" min-width="180">
          <template #default="{ row }">
            <span class="da-mono">{{ targetTable(row) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="当前版本" width="96">
          <template #default="{ row }">v{{ row.currentVersion }}</template>
        </el-table-column>
        <el-table-column label="更新时间" min-width="170">
          <template #default="{ row }">{{ formatTime(row.updatedAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="380">
          <template #default="{ row }">
            <div class="table-actions">
              <el-button
                link
                type="primary"
                :loading="detailLoadingId === row.id"
                :data-test="`flink-sql-detail-${row.id}`"
                @click="openDetail(row)"
              >
                详情
              </el-button>
              <el-button
                link
                type="primary"
                :data-test="`flink-sql-edit-${row.id}`"
                @click="openEdit(row)"
              >
                编辑
              </el-button>
              <el-button
                link
                type="primary"
                :data-test="`flink-sql-versions-${row.id}`"
                @click="openVersions(row)"
              >
                版本历史
              </el-button>
              <el-button
                link
                type="primary"
                :data-test="`flink-sql-runs-${row.id}`"
                @click="openRuns(row)"
              >
                运行
              </el-button>
              <el-button
                link
                type="danger"
                :loading="deletingId === row.id"
                :data-test="`flink-sql-delete-${row.id}`"
                @click="handleDelete(row)"
              >
                删除
              </el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <FlinkSqlTaskEditorDialog
      v-model="editorVisible"
      :datasources="props.datasources"
      :task="editorTask"
      :source-version="editorSourceVersion"
      @saved="handleSaved"
    />
    <FlinkSqlTaskDetailDialog v-model="detailVisible" :task="detailTask" />
    <FlinkSqlVersionsDialog
      v-model="versionsVisible"
      :task="versionsTask"
      @reopen="openFromVersion"
    />
    <FlinkSqlRunsDialog v-model="runsVisible" :task="runsTask" />
  </section>
</template>

<style scoped>
.flink-sql-tasks {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-3);
}

.table-panel {
  min-width: 0;
}

.task-name {
  color: var(--da-text-strong);
  font-weight: 600;
}

.task-desc {
  margin-top: 2px;
  overflow: hidden;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.table-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0 var(--da-space-1);
}
</style>
