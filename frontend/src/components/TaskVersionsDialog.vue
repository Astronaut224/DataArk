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
    <!--
      版本表头单独一行：版本数、以及"选中一行看 pipeline"的提示。
      原来表格没有任何表头信息，用户不知道一共有几个版本、也不知道点行会发生什么。
    -->
    <div class="versions-head">
      <span class="versions-title">历史版本</span>
      <span class="da-count">{{ versions.length }}</span>
      <span class="da-grow" />
      <span class="versions-tip">选中一行查看该版本的 pipeline</span>
    </div>

    <el-table
      v-loading="loading"
      :data="versions"
      size="small"
      highlight-current-row
      max-height="240"
      class="versions-table"
      data-test="task-versions"
      @current-change="(row: TaskVersion | null) => (selected = row)"
    >
      <el-table-column prop="version" label="版本" width="90">
        <template #default="{ row }">
          <span class="version-no">v{{ row.version }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="createdAt" label="创建时间" width="200">
        <template #default="{ row }">
          <span class="mono">{{ row.createdAt.replace('T', ' ').slice(0, 19) }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="createdBy" label="操作者" width="110" />
      <el-table-column label="校验和" width="150">
        <template #default="{ row }">
          <span class="mono checksum">{{ shortChecksum(row.checksum) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="表 / 字段" width="140">
        <template #default="{ row }">
          <span class="da-num">{{ row.tables.length }} 表 / {{ fieldCount(row.tables) }} 字段</span>
        </template>
      </el-table-column>
      <el-table-column label="说明">
        <template #default="{ row }">
          <span class="version-note">并行度 {{ row.parallelism }} · {{ row.schemaChangeBehavior }}</span>
        </template>
      </el-table-column>
    </el-table>

    <div v-if="selected" class="version-detail">
      <div class="version-detail-title">
        <span class="mono">v{{ selected.version }}</span> 的 pipeline（密码已脱敏）
      </div>
      <pre v-if="selected.yamlPreview" class="yaml" data-test="task-version-yaml">{{ selected.yamlPreview }}</pre>
      <el-empty v-else description="该版本没有 YAML 预览" :image-size="60" />
    </div>

    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.versions-head {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  margin-bottom: var(--da-space-2);
}

.versions-title {
  font-size: var(--da-font-base);
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.versions-tip {
  color: var(--da-text-faint);
  font-size: var(--da-font-sm);
}

/* 版本表加一圈发丝线：一张没有边框的白表直接铺在弹窗白底上，"表"的边界会消失 */
.versions-table.versions-table {
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  overflow: hidden;
}

/* 版本号是这张表的主键，用等宽数字 + 强调色，扫一眼就能定位 */
.version-no {
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  font-variant-numeric: tabular-nums;
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.mono {
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  font-variant-numeric: tabular-nums;
}

/* 校验和只是比对用，弱化到次要色，不与操作者/时间抢注意力 */
.checksum {
  color: var(--da-text-muted);
}

.version-note {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.version-detail {
  margin-top: var(--da-space-3);
}

.version-detail-title {
  margin-bottom: var(--da-space-2);
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-medium);
  color: var(--da-text-muted);
}

.version-detail-title .mono {
  color: var(--da-text-strong);
  font-weight: var(--da-weight-semibold);
}

/* YAML 预览：等宽 + 次级底，用发丝线框起来（它是一份文件，不是正文段落） */
.yaml {
  max-height: 260px;
  overflow: auto;
  margin: 0;
  padding: var(--da-space-3);
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-surface-2);
  color: var(--da-text);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-2xs);
  line-height: var(--da-line);
}
</style>
