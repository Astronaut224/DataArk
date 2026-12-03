<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  ElAlert,
  ElButton,
  ElCheckbox,
  ElDialog,
  ElInput,
  ElTable,
  ElTableColumn,
  ElTag,
} from 'element-plus'
import { cancelRepair, confirmRepair, planRepair } from '@/api/repair'
import { confirmDanger, errorMessage, notifyError, notifySuccess } from '@/utils/feedback'
import {
  REPAIR_STATUS_LABEL,
  REPAIR_STATUS_TAG,
  canCancelRepair,
  canConfirmRepair,
  type RepairView,
} from '@/types/repair'

/**
 * 多余键修复（B29）——**删除生产数据**。
 *
 * 界面按后端的"两步"照抄，绝不合并：
 *   1. 第一步只做「复核并生成计划」，返回要删的键与快照，**一行都不删**；
 *   2. 第二步才「确认执行删除」，并且再弹一次确认框。
 *
 * 为什么这么啰嗦：这是全平台唯一不可逆的操作。少点一次确认，
 * 代价就是生产库里少了不该少的行，而且没有自动回滚。
 */
const props = defineProps<{
  modelValue: boolean
  taskId: string
  /** 依据的核对作业（必须已完成且未被截断） */
  reconcileJobId: string
  /** 核对报告里的多余键数量，仅用于提示；真实依据是计划阶段的复核 */
  extraKeys?: number
}>()

const emit = defineEmits<{ 'update:modelValue': [boolean]; done: [] }>()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const reason = ref('')
const acknowledged = ref(false)
const busy = ref(false)
const plan = ref<RepairView | null>(null)

watch(
  () => props.modelValue,
  (open) => {
    if (open) {
      plan.value = null
      reason.value = ''
      acknowledged.value = false
    }
  },
)

const canSubmitPlan = computed(
  () => acknowledged.value && reason.value.trim().length > 0 && !busy.value,
)

async function onCreatePlan() {
  if (!props.taskId) {
    return
  }
  if (!acknowledged.value) {
    notifyError('请先勾选「我了解这是删除生产数据」')
    return
  }
  if (!reason.value.trim()) {
    notifyError('请填写删除原因（会写入审计）')
    return
  }
  busy.value = true
  try {
    plan.value = await planRepair(props.taskId, {
      reconcileJobId: props.reconcileJobId,
      reason: reason.value.trim(),
      acknowledgeDestructive: true,
    })
    notifySuccess(`已生成计划：将删除 ${plan.value.plannedKeys} 行（尚未删除）`)
  } catch (error) {
    notifyError(errorMessage(error, '生成修复计划失败'))
  } finally {
    busy.value = false
  }
}

async function onConfirm() {
  const current = plan.value
  if (!current) {
    return
  }
  const ok = await confirmDanger(
    `将从目标表删除 ${current.plannedKeys} 行（依据执行前的复核结果）。`
      + '删除不可自动回滚，删除前快照仅用于人工追溯。确认删除？',
    '确认删除生产数据？',
  )
  if (!ok) {
    return
  }
  busy.value = true
  try {
    const result = await confirmRepair(current.id)
    plan.value = result
    if (result.status === 'SUCCEEDED') {
      notifySuccess(`已执行：删除 ${result.deletedRows} 行，跳过 ${result.skippedKeys} 个已不多余的键`)
    } else {
      notifyError(result.message ?? '修复执行失败')
    }
    emit('done')
  } catch (error) {
    notifyError(errorMessage(error, '执行修复失败'))
  } finally {
    busy.value = false
  }
}

async function onCancelPlan() {
  const current = plan.value
  if (!current) {
    return
  }
  busy.value = true
  try {
    plan.value = await cancelRepair(current.id)
    notifySuccess('已取消计划，未删除任何数据')
  } catch (error) {
    notifyError(errorMessage(error, '取消修复计划失败'))
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <el-dialog
    v-model="visible"
    title="修复多余键（删除目标端多余行）"
    width="min(720px, 94vw)"
    append-to-body
    data-test="repair-dialog"
  >
    <el-alert
      type="warning"
      :closable="false"
      show-icon
      data-test="repair-warning"
      title="这是删除生产数据的操作，且不可自动回滚"
      description="只删除「源端已不存在、目标端仍存在」的键；删除前会留快照，执行前会再复核一次（源端已补回的键不会被删）。"
    />

    <div class="meta">
      <span>核对报告中的多余键：<b data-test="repair-extra-count">{{ extraKeys ?? '—' }}</b></span>
      <span class="hint">真实依据是下方计划阶段的复核结果，二者可能不同</span>
    </div>

    <!-- 第一步：只生成计划，不删任何数据 -->
    <div v-if="!plan" class="form" data-test="repair-form">
      <div class="row">
        <span class="label">删除原因（写入审计）</span>
        <el-input
          v-model="reason"
          type="textarea"
          :rows="2"
          maxlength="200"
          show-word-limit
          placeholder="例如：目标端存在源端已删除的历史订单，运营确认清理"
          data-test="repair-reason"
        />
      </div>
      <el-checkbox v-model="acknowledged" data-test="repair-ack">
        我了解这是删除生产数据，删除后不可自动回滚
      </el-checkbox>
      <div class="row">
        <el-button
          type="primary"
          :loading="busy"
          :disabled="!canSubmitPlan"
          data-test="repair-plan"
          @click="onCreatePlan"
        >
          复核并生成计划（不删除）
        </el-button>
        <span class="hint">这一步不会删除任何数据，只返回要删的键与快照。</span>
      </div>
    </div>

    <!-- 第二步：确认执行 -->
    <div v-else class="result" data-test="repair-result">
      <div class="row">
        <el-tag :type="REPAIR_STATUS_TAG[plan.status]" size="small" data-test="repair-status">
          {{ REPAIR_STATUS_LABEL[plan.status] }}
        </el-tag>
        <span class="mono" data-test="repair-id">{{ plan.id }}</span>
        <span>计划删除 <b data-test="repair-planned">{{ plan.plannedKeys }}</b> 行</span>
        <span v-if="plan.status !== 'PENDING'">
          已删除 <b data-test="repair-deleted">{{ plan.deletedRows }}</b> 行 ·
          跳过 <b data-test="repair-skipped">{{ plan.skippedKeys }}</b> 个
        </span>
      </div>

      <el-alert
        v-if="plan.status === 'PENDING'"
        class="inline-tip"
        type="info"
        :closable="false"
        show-icon
        title="尚未删除任何数据：确认后才会执行，且执行前会再复核一次"
        data-test="repair-pending-tip"
      />
      <el-alert
        v-if="plan.status === 'FAILED'"
        class="inline-tip"
        type="error"
        :closable="false"
        show-icon
        :title="plan.message ?? '执行失败'"
        data-test="repair-failed-tip"
      />
      <div v-if="plan.status === 'SUCCEEDED'" class="message" data-test="repair-message">
        {{ plan.message }}
      </div>

      <el-table
        v-if="plan.snapshotSample?.length"
        :data="plan.snapshotSample"
        size="small"
        max-height="240"
        class="snapshot"
        data-test="repair-snapshot"
      >
        <el-table-column prop="key" label="键" min-width="140" />
        <el-table-column label="行值（键列在前）" min-width="320">
          <template #default="{ row }">
            <span class="mono">{{ (row.values ?? []).join(' | ') }}</span>
          </template>
        </el-table-column>
      </el-table>
      <div v-if="plan.snapshotSample?.length" class="hint">
        以上为快照样本（完整快照已存库，供人工追溯与手工回补）。
      </div>

      <div class="row actions">
        <el-button
          v-if="canConfirmRepair(plan)"
          type="danger"
          :loading="busy"
          data-test="repair-confirm"
          @click="onConfirm"
        >
          确认执行删除
        </el-button>
        <el-button
          v-if="canCancelRepair(plan)"
          :loading="busy"
          data-test="repair-cancel"
          @click="onCancelPlan"
        >
          取消计划（不删除）
        </el-button>
        <el-button v-if="!plan.status || plan.status !== 'PENDING'" data-test="repair-close" @click="visible = false">
          关闭
        </el-button>
      </div>
    </div>
  </el-dialog>
</template>

<style scoped>
.meta {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin: 10px 0;
  font-size: 13px;
}

.form {
  display: flex;
  flex-direction: column;
  gap: 10px;
  margin-top: 6px;
}

.row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.label {
  font-size: 12px;
  color: var(--el-text-color-regular);
}

.hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.mono {
  font-family: var(--el-font-family-mono, monospace);
  font-size: 12px;
}

.result {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.inline-tip {
  margin-top: 4px;
}

.message {
  font-size: 12px;
  color: var(--el-text-color-regular);
  word-break: break-all;
}

.snapshot {
  margin-top: 4px;
}

.actions {
  margin-top: 6px;
}
</style>
