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
    <!--
      危险动作的说明块：左侧一条危险色刻度 + 浅危险底。
      之前这段文字是正文里的一段普通 <p>，和下面的输入框挤在一起，
      而它是这个弹窗里唯一说明「代价」的地方——读漏了就会有人以为只是"重跑一次"。
    -->
    <div class="danger-note">
      <p class="danger-note__text">
        任务 <strong>{{ item?.taskName }}</strong> 没有可用的 checkpoint 或同版本保存点。
        全量重扫会<strong>重读整张表</strong>，期间这张表在 Doris 侧的数据是滞后的，
        完成后建议跑一次数据核对。
      </p>
    </div>

    <div class="reason-field">
      <div class="reason-label">
        <span>原因</span>
        <span class="reason-required">必填</span>
      </div>
      <el-input
        v-model="reason"
        type="textarea"
        :rows="3"
        maxlength="200"
        show-word-limit
        placeholder="必须填写原因（会写进审计）：例如「表数据已全乱，接受重读整张表」"
        data-test="recovery-confirm-reason"
      />
    </div>

    <template #footer>
      <el-button data-test="recovery-confirm-cancel" @click="visible = false">取消</el-button>
      <!--
        确认动作改成 danger：它上面仍然保留一次「取消」，
        但按钮本身必须是危险色，否则和普通「确定」长得一样（这是不可逆动作）。
      -->
      <el-button
        type="danger"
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
/* 说明块：用危险色的浅底与左刻度，不整段染红 —— 整段红字在暗色下反而读不清 */
.danger-note {
  padding: var(--da-space-3) var(--da-space-3) var(--da-space-3) var(--da-space-4);
  border: 1px solid var(--da-border);
  border-left: 3px solid var(--da-danger);
  border-radius: var(--da-radius);
  background: var(--da-danger-soft);
}

.danger-note__text {
  margin: 0;
  line-height: var(--da-line-relaxed);
  color: var(--da-text);
  font-size: var(--da-font-base);
}

.danger-note__text strong {
  color: var(--da-text-strong);
  font-weight: var(--da-weight-semibold);
}

.reason-field {
  margin-top: var(--da-space-4);
}

.reason-label {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  margin-bottom: var(--da-space-1);
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-medium);
  color: var(--da-text-muted);
}

/* 必填标记用危险色的小胶囊，而不是红色星号：星号太小，在密集表单里看不见 */
.reason-required {
  padding: 0 5px;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-xs);
  background: var(--da-danger-soft);
  color: var(--da-danger);
  font-size: var(--da-font-2xs);
  line-height: 16px;
}
</style>
