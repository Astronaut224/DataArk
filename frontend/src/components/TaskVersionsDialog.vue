<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { listVersions } from '@/api/task'
import type { SyncTask, TaskVersion } from '@/types/task'
import { errorMessage, notifyError } from '@/utils/feedback'

const props = defineProps<{
  modelValue: boolean
  task: SyncTask | null
}>()

const emit = defineEmits<{ 'update:modelValue': [value: boolean] }>()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const versions = ref<TaskVersion[]>([])
const loading = ref(false)
const selected = ref<TaskVersion | null>(null)

watch(visible, async (open) => {
  if (!open || !props.task) {
    return
  }
  loading.value = true
  selected.value = null
  try {
    versions.value = await listVersions(props.task.id)
    selected.value = versions.value[0] ?? null
  } catch (error) {
    versions.value = []
    notifyError(errorMessage(error))
  } finally {
    loading.value = false
  }
})

function shortChecksum(checksum: string): string {
  return checksum ? checksum.slice(0, 12) : '-'
}

/** 版本里的字段总数（模板表达式里不能写类型注解，放到方法中）。 */
function fieldCount(tables: TaskVersion['tables']): number {
  return tables.reduce((total, table) => total + (table.columns?.length ?? 0), 0)
}
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="`版本记录 · ${task?.name ?? ''}`"
    width="min(880px, 94vw)"
    top="8vh"
    data-test="task-versions-dialog"
  >
    <el-table
      v-loading="loading"
      :data="versions"
      size="small"
      highlight-current-row
      max-height="240"
      data-test="task-versions"
      @current-change="(row: TaskVersion | null) => (selected = row)"
    >
      <el-table-column prop="version" label="版本" width="90">
        <template #default="{ row }">v{{ row.version }}</template>
      </el-table-column>
      <el-table-column prop="createdAt" label="创建时间" width="200" />
      <el-table-column prop="createdBy" label="操作者" width="110" />
      <el-table-column label="校验和" width="150">
        <template #default="{ row }">{{ shortChecksum(row.checksum) }}</template>
      </el-table-column>
      <el-table-column label="表 / 字段" width="140">
        <template #default="{ row }">
          {{ row.tables.length }} 表 / {{ fieldCount(row.tables) }} 字段
        </template>
      </el-table-column>
      <el-table-column label="说明">
        <template #default="{ row }">
          <span class="version-note">并行度 {{ row.parallelism }} · {{ row.schemaChangeBehavior }}</span>
        </template>
      </el-table-column>
    </el-table>

    <div v-if="selected" class="version-detail">
      <div class="version-detail-title">v{{ selected.version }} 的 pipeline（密码已脱敏）</div>
      <pre v-if="selected.yamlPreview" class="yaml" data-test="task-version-yaml">{{ selected.yamlPreview }}</pre>
      <el-empty v-else description="该版本没有 YAML 预览" :image-size="60" />
    </div>

    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.version-note {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.version-detail {
  margin-top: 16px;
}
.version-detail-title {
  margin-bottom: 8px;
  font-weight: 600;
}
.yaml {
  max-height: 260px;
  overflow: auto;
  padding: 12px;
  border-radius: 6px;
  background: var(--el-fill-color-light);
  font-size: 12px;
  line-height: 1.5;
}
</style>
