<script setup lang="ts">
import { computed } from 'vue'
import FlinkSqlSnapshotView from '@/components/FlinkSqlSnapshotView.vue'
import type { FlinkSqlTask } from '@/types/flinkSql'

const props = defineProps<{
  modelValue: boolean
  task: FlinkSqlTask | null
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})
</script>

<template>
  <el-dialog
    v-model="visible"
    title="Flink SQL 任务详情"
    width="960px"
    data-test="flink-sql-detail-dialog"
  >
    <template v-if="task">
      <div class="detail-head">
        <div>
          <h3>{{ task.name }}</h3>
          <p v-if="task.description">{{ task.description }}</p>
        </div>
      </div>
      <FlinkSqlSnapshotView
        :spec="task.spec"
        :task-name="task.name"
        :version="task.currentVersion"
        :checksum="task.latestChecksum"
        :created-by="task.currentVersionCreatedBy"
        :created-at="task.currentVersionCreatedAt"
        current
      />
    </template>
    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.detail-head {
  margin-bottom: var(--da-space-2);
}

.detail-head h3 {
  margin: 0;
  font-size: var(--da-font-lg);
}

.detail-head p {
  margin: var(--da-space-1) 0 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.6;
}
</style>
