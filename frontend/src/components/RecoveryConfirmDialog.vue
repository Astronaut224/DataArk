<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { RecoveryItem } from '@/types/recovery'

/**
 * 确认「全量重扫」弹窗（B69 A3 / ADR-0057 决策 2）。
 *
 * <p>这是平台上唯一一个「替人执行全量重扫」的入口，所以单独成组件、把代价讲清楚：
 * 重读整张表、期间该表数据滞后、建议事后核对。**原因必填**——审计要能回答
 * 「当时为什么选全量重扫」，而不是只留一条"某人点了确认"。
 *
 * <p>为什么不在父页面里内联：这段文案与校验是本功能里最需要被单独审视的部分，
 * 混在列表页面里既不好测也不好改（与 `ExtraKeyRepairDialog` 同一取舍）。
 */
const props = defineProps<{
  modelValue: boolean
  item: RecoveryItem | null
  busy?: boolean
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  confirm: [reason: string]
}>()

const reason = ref('')

// 每次打开都清空：上一次的原因不能被复用（那是另一张表的决定）
watch(() => props.modelValue, (open) => {
  if (open) {
    reason.value = ''
  }
})

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const canSubmit = computed(() => reason.value.trim().length > 0 && !props.busy)

function submit(): void {
  if (!canSubmit.value) {
    return
  }
  emit('confirm', reason.value.trim())
}
</script>

<template>
  <el-dialog v-model="visible" title="确认全量重扫" width="520" data-test="recovery-confirm-dialog">
    <p class="dialog-text">
      任务 <strong>{{ item?.taskName }}</strong> 没有可用的 checkpoint 或同版本保存点。
      全量重扫会<strong>重读整张表</strong>，期间这张表在 Doris 侧的数据是滞后的，
      完成后建议跑一次数据核对。
    </p>
    <el-input
      v-model="reason"
      type="textarea"
      :rows="3"
      maxlength="200"
      show-word-limit
      placeholder="必须填写原因（会写进审计）：例如「表数据已全乱，接受重读整张表」"
      data-test="recovery-confirm-reason"
    />
    <template #footer>
      <el-button data-test="recovery-confirm-cancel" @click="visible = false">取消</el-button>
      <el-button
        type="warning"
        :disabled="!canSubmit"
        :loading="busy"
        data-test="recovery-confirm-submit"
        @click="submit"
      >
        确认全量重扫
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.dialog-text {
  margin: 0 0 var(--da-space-2);
  line-height: 1.6;
  color: var(--da-text-base);
}
</style>
