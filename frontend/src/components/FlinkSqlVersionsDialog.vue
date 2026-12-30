<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  getFlinkSqlTaskVersion,
  isFlinkSqlDisabled,
  listFlinkSqlTaskVersions,
} from '@/api/flinkSql'
import FlinkSqlSnapshotView from '@/components/FlinkSqlSnapshotView.vue'
import { errorMessage } from '@/utils/feedback'
import type { FlinkSqlTask, FlinkSqlTaskVersion } from '@/types/flinkSql'

const props = defineProps<{
  modelValue: boolean
  task: FlinkSqlTask | null
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  reopen: [version: FlinkSqlTaskVersion]
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const versions = ref<FlinkSqlTaskVersion[]>([])
const loading = ref(false)
const error = ref('')
const selected = ref<FlinkSqlTaskVersion | null>(null)
const detailLoading = ref(false)

async function loadVersions(): Promise<void> {
  if (!props.task) return
  loading.value = true
  error.value = ''
  selected.value = null
  try {
    versions.value = await listFlinkSqlTaskVersions(props.task.id)
  } catch (e) {
    versions.value = []
    error.value = isFlinkSqlDisabled(e)
      ? 'Flink SQL 流式任务功能未启用（dataark.flink-sql.enabled=false）。'
      : `读取版本历史失败：${errorMessage(e)}`
  } finally {
    loading.value = false
  }
}

async function viewVersion(version: FlinkSqlTaskVersion): Promise<void> {
  if (!props.task) return
  detailLoading.value = true
  error.value = ''
  try {
    selected.value = await getFlinkSqlTaskVersion(props.task.id, version.version)
  } catch (e) {
    error.value = isFlinkSqlDisabled(e)
      ? 'Flink SQL 流式任务功能未启用（dataark.flink-sql.enabled=false）。'
      : `读取版本详情失败：${errorMessage(e)}`
  } finally {
    detailLoading.value = false
  }
}

function reopenVersion(version: FlinkSqlTaskVersion): void {
  emit('update:modelValue', false)
  emit('reopen', version)
}

function formatTime(value: string): string {
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN', { hour12: false })
}

watch(
  [() => props.modelValue, () => props.task?.id],
  ([open]) => {
    if (open) void loadVersions()
  },
)
</script>

<template>
  <el-dialog
    v-model="visible"
    title="版本历史（不可变）"
    width="1080px"
    top="5vh"
    data-test="flink-sql-versions-dialog"
  >
    <div class="versions">
      <el-alert
        v-if="error"
        type="error"
        :closable="false"
        show-icon
        :title="error"
        data-test="flink-sql-versions-error"
      />
      <el-table
        v-loading="loading"
        :data="versions"
        empty-text="暂无版本"
        data-test="flink-sql-versions-table"
      >
        <el-table-column label="版本" width="96">
          <template #default="{ row }">
            v{{ row.version }}
            <el-tag
              v-if="task && row.version === task.currentVersion"
              type="success"
              size="small"
              effect="plain"
            >
              当前
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="创建时间" min-width="170">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column prop="createdBy" label="创建人" width="120" />
        <el-table-column label="校验和" min-width="160">
          <template #default="{ row }">
            <code class="da-mono">{{ row.checksum.slice(0, 16) }}…</code>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="150">
          <template #default="{ row }">
            <el-button
              link
              type="primary"
              :loading="detailLoading && selected?.version === row.version"
              :data-test="`flink-sql-version-view-${row.version}`"
              @click="viewVersion(row)"
            >
              查看
            </el-button>
            <el-button
              link
              type="primary"
              :data-test="`flink-sql-version-reopen-${row.version}`"
              @click="reopenVersion(row)"
            >
              重开
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <div v-if="selected" class="version-detail" data-test="flink-sql-version-detail">
        <h4>版本 v{{ selected.version }} 快照（保存时）</h4>
        <FlinkSqlSnapshotView
          :spec="selected.spec"
          :task-name="task?.name"
          :version="selected.version"
          :checksum="selected.checksum"
          :created-by="selected.createdBy"
          :created-at="selected.createdAt"
        />
      </div>
    </div>
    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.versions {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
  max-height: 72vh;
  overflow: auto;
}

.version-detail h4 {
  margin: 0 0 var(--da-space-2);
  font-size: var(--da-font-base);
}
</style>
