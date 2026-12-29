<script setup lang="ts">
import { computed } from 'vue'
import FlinkSqlWorkbench from '@/components/FlinkSqlWorkbench.vue'
import type { DataSource } from '@/types/datasource'
import type { FlinkSqlTask } from '@/types/flinkSql'

const props = defineProps<{
  modelValue: boolean
  datasources: DataSource[]
  task: FlinkSqlTask | null
  sourceVersion?: number | null
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  saved: [task: FlinkSqlTask]
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const title = computed(() => {
  if (!props.task) return '新建 Flink SQL 任务'
  if (props.sourceVersion !== null && props.sourceVersion !== undefined) {
    return `从版本 v${props.sourceVersion} 重新编辑`
  }
  return '编辑 Flink SQL 任务'
})

function handleSaved(saved: FlinkSqlTask): void {
  emit('saved', saved)
  visible.value = false
}
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="title"
    width="1120px"
    top="4vh"
    destroy-on-close
    data-test="flink-sql-editor-dialog"
  >
    <FlinkSqlWorkbench
      v-if="visible"
      :datasources="datasources"
      :task="task"
      :source-version="sourceVersion"
      embedded
      @saved="handleSaved"
    />
  </el-dialog>
</template>
