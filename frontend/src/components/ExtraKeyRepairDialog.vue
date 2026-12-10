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
import { cancelRepair, confirmRepair, getRepair, listRepairs, planRepair } from '@/api/repair'
import { ApiError, isTimeoutError } from '@/api/errors'
import { confirmDanger, errorMessage, notifyError, notifyInfo, notifySuccess, notifyWarning } from '@/utils/feedback'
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
/** 载入"已存在但未确认"的计划时的忙碌态（与生成计划分开，避免两个按钮互相冒充 loading）。 */
const loadingExisting = ref(false)
const plan = ref<RepairView | null>(null)

/**
 * 把后端已有的待确认计划载进弹窗。
 *
 * <p>为什么必须有这一步：计划是**服务端事实**——复核一次要重扫两侧全表，大表几十秒到几分钟，
 * 前端很可能先超时。超时的那次请求在后端继续跑并落了 `PENDING`；
 * 如果界面只知道"这次请求失败了"，用户就会再点一次、再撞 409，
 * 而那份计划既看不见也确认不了（现场 2026-12-04 正是这样卡住）。
 *
 * <p>`reconcileJobId` 不一致时也载入（否则同一任务永远卡在 409），但要明确提示它来自另一次核对。
 *
 * @returns 是否载入了一份待确认计划
 */
async function loadPendingPlan(): Promise<boolean> {
  if (!props.taskId) {
    return false
  }
  loadingExisting.value = true
  try {
    const list = await listRepairs(props.taskId)
    const pending = (list ?? []).find((item) => item.status === 'PENDING') ?? null
    if (!pending) {
      return false
    }
    plan.value = pending
    if (pending.reconcileJobId === props.reconcileJobId) {
      notifyInfo(`已载入上次生成但未确认的计划（${pending.id}），本次未重新复核`)
    } else {
      notifyWarning(
        `该任务已有一份待确认的计划（${pending.id}），它依据的是另一次核对`
          + `（${pending.reconcileJobId}）；请先确认或取消它`,
      )
    }
    return true
  } catch {
    // 列不出来不影响主流程（真要报错，下面的操作自己会报），这里只静默失败
    return false
  } finally {
    loadingExisting.value = false
  }
}

watch(
  () => props.modelValue,
  (open) => {
    if (open) {
      plan.value = null
      reason.value = ''
      acknowledged.value = false
      // 打开即对齐服务端：上一次可能超时了，但计划其实已经生成
      void loadPendingPlan()
    }
  },
  // 组件挂载时就是打开状态（父组件 v-model 初值为 true）也要对齐一次
  { immediate: true },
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
    if (isTimeoutError(error)) {
      // 超时 ≠ 失败：后端可能仍在复核，也可能已经落库。
      // 先试一次把已有计划载进来；没有就告诉用户怎么继续，别让人误以为要重来。
      notifyInfo(
        '复核仍在后端执行（大表可能超过 1 分钟）。超时不代表失败：'
          + '稍后点「载入待确认计划」即可，不要重复生成',
      )
      await loadPendingPlan()
    } else if (error instanceof ApiError && error.status === 409) {
      // 409「已有待确认的修复」不是死路：把那一份载进来，让用户确认或取消
      const loaded = await loadPendingPlan()
      if (!loaded) {
        notifyError(errorMessage(error, '生成修复计划失败'))
      }
    } else {
      notifyError(errorMessage(error, '生成修复计划失败'))
    }
  } finally {
    busy.value = false
  }
}

/** 「载入待确认计划」：超时/409 之后的一键恢复入口（不重新复核、不删数据）。 */
async function onReload() {
  const loaded = await loadPendingPlan()
  if (!loaded) {
    notifyInfo('当前没有待确认的修复计划：可以再次生成（不删除任何数据）')
  }
}

/**
 * 按修复 id 查真实状态。
 *
 * <p>删除是「重扫 + 分批 DELETE」，前端超时**不代表没删**。超时后必须回查状态，
 * 而不是让用户再点一次确认（那只会得到 409，更让人确定"失败了"）。
 */
async function refreshPlan() {
  const current = plan.value
  if (!current) {
    return
  }
  try {
    plan.value = await getRepair(current.id)
  } catch (error) {
    notifyError(errorMessage(error, '刷新修复状态失败'))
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
    if (isTimeoutError(error)) {
      // 执行请求超时 ≠ 没删：后端可能还在复核/分批删除。回查状态，别让用户重复确认。
      notifyInfo(
        '执行请求未在超时前返回：后端可能仍在复核/删除。'
          + '请稍后点「刷新状态」确认结果，不要重复确认',
      )
      await refreshPlan()
    } else {
      notifyError(errorMessage(error, '执行修复失败'))
    }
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
      <span>核对报告中的多余键：<b class="num" data-test="repair-extra-count">{{ extraKeys ?? '—' }}</b></span>
      <span class="hint">真实依据是下方计划阶段的复核结果，二者可能不同</span>
    </div>

    <!--
      两步进度条：后端本来就是"先出计划、再执行删除"两段，
      界面上原来只有"表单 → 结果"的隐式切换，用户不知道自己在第几步、下一步会发生什么。
      纯展示，步骤仍然由 `plan` 是否存在决定（不改任何逻辑）。
    -->
    <div class="steps">
      <span class="step" :class="{ 'is-active': !plan, 'is-done': !!plan }">
        <span class="step__no">1</span>复核并生成计划
      </span>
      <span class="step" :class="{ 'is-active': !!plan }">
        <span class="step__no">2</span>确认执行删除
      </span>
    </div>

    <!-- 第一步：只生成计划，不删任何数据 -->
    <div v-if="!plan" class="form" data-test="repair-form">
      <!--
        「只生成计划」的承诺单独成块，而不是混在按钮右边的一行小字里：
        这个弹窗的标题写着"修复"，最容易的误解就是"点一下就删了"。
      -->
      <div class="plan-notice">
        <span class="plan-notice__title">只生成计划，不删除任何数据</span>
        <span class="plan-notice__body">这一步不会删除任何数据，只返回要删的键与快照。</span>
      </div>

      <div class="field">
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
        <el-button
          :loading="loadingExisting"
          data-test="repair-reload"
          @click="onReload"
        >
          载入待确认计划
        </el-button>
      </div>

      <div class="slow-tip" data-test="repair-slow-tip">
        复核要重新扫两侧全表，几十万行的表可能要 1 分钟以上；超时不代表失败——
        完成后点「载入待确认计划」即可，重复点击不会生成第二份。
      </div>
    </div>

    <!-- 第二步：确认执行 -->
    <div v-else class="result" data-test="repair-result">
      <div class="result-head">
        <el-tag :type="REPAIR_STATUS_TAG[plan.status]" size="small" data-test="repair-status">
          {{ REPAIR_STATUS_LABEL[plan.status] }}
        </el-tag>
        <span class="mono id" data-test="repair-id">{{ plan.id }}</span>
        <span class="result-count">计划删除 <b class="num" data-test="repair-planned">{{ plan.plannedKeys }}</b> 行</span>
        <span v-if="plan.status !== 'PENDING'" class="result-count">
          已删除 <b class="num" data-test="repair-deleted">{{ plan.deletedRows }}</b> 行 ·
          跳过 <b class="num" data-test="repair-skipped">{{ plan.skippedKeys }}</b> 个
        </span>
        <span v-if="plan.reconcileJobId !== reconcileJobId" class="hint" data-test="repair-other-job">
          依据另一次核对（{{ plan.reconcileJobId }}），不是本页这次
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

      <!-- 键样本：等宽 + 发丝线行。这是"到底要删哪些行"的唯一证据，必须像数据而不是像文案 -->
      <div v-if="plan.snapshotSample?.length" class="keys-panel">
        <div class="keys-panel__head">
          <span class="keys-panel__title">快照样本</span>
          <span class="da-count">{{ plan.snapshotSample.length }}</span>
          <span class="da-grow" />
          <span class="keys-panel__hint">键列在前，竖线分隔</span>
        </div>
        <el-table
          :data="plan.snapshotSample"
          size="small"
          max-height="240"
          class="keys-table"
          data-test="repair-snapshot"
        >
          <el-table-column label="键" min-width="140">
            <template #default="{ row }">
              <span class="mono key-cell">{{ row.key }}</span>
            </template>
          </el-table-column>
          <el-table-column label="行值（键列在前）" min-width="320">
            <template #default="{ row }">
              <span class="mono key-cells">{{ (row.values ?? []).join(' | ') }}</span>
            </template>
          </el-table-column>
        </el-table>
      </div>
      <!-- 这句原文保留在表下：它说明"表里看到的只是样本"，删之前必须读到的边界 -->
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
        <el-button
          :loading="busy"
          data-test="repair-refresh"
          @click="refreshPlan"
        >
          刷新状态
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
  gap: var(--da-space-2);
  flex-wrap: wrap;
  margin: var(--da-space-3) 0 var(--da-space-2);
  font-size: var(--da-font-base);
  color: var(--da-text);
}

.num {
  font-variant-numeric: tabular-nums;
  color: var(--da-text-strong);
}

/* ── 两步进度条 ───────────────────────────────────────────────── */
.steps {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  margin-bottom: var(--da-space-3);
}

.step {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 10px 3px 4px;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-pill);
  background: var(--da-surface-2);
  color: var(--da-text-faint);
  font-size: var(--da-font-sm);
  white-space: nowrap;
}

/* 当前步用墨色描边而不是琥珀：琥珀在这套体系里只做"指示"，不做"当前状态"的填充 */
.step.is-active {
  border-color: var(--da-border-strong);
  background: var(--da-surface);
  color: var(--da-text-strong);
  font-weight: var(--da-weight-medium);
}

.step.is-done {
  border-color: var(--da-border);
  background: var(--da-success-soft);
  color: var(--da-success);
}

.step__no {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  border-radius: 50%;
  background: var(--da-surface-3);
  color: var(--da-text-muted);
  font-size: var(--da-font-2xs);
  font-variant-numeric: tabular-nums;
}

.step.is-active .step__no {
  background: var(--da-cta-bg);
  color: var(--da-cta-fg);
}

.step.is-done .step__no {
  background: var(--da-success);
  color: var(--da-text-invert);
}

.form {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-3);
}

/*
 * 「只生成计划，不删除」的承诺块：成功色左刻度 + 浅绿底。
 * 用绿色而不是琥珀：它描述的是"现在什么都没发生"，是安全状态。
 */
.plan-notice {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 7px var(--da-space-3);
  border: 1px solid var(--da-border);
  border-left: 3px solid var(--da-success);
  border-radius: var(--da-radius);
  background: var(--da-success-soft);
}

.plan-notice__title {
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-semibold);
  color: var(--da-success);
}

.plan-notice__body {
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
  line-height: var(--da-line-relaxed);
}

.field {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-1);
}

.row {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

.label {
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-medium);
  color: var(--da-text-muted);
}

.hint {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.mono {
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
}

.id {
  color: var(--da-text-muted);
}

.slow-tip {
  padding: 6px var(--da-space-3);
  border-left: 2px solid var(--da-warning);
  border-radius: 0 var(--da-radius-xs) var(--da-radius-xs) 0;
  background: var(--da-warning-soft);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.result {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
}

.result-head {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

.result-count {
  font-size: var(--da-font-sm);
  color: var(--da-text);
}

.inline-tip {
  margin-top: 0;
}

.message {
  font-size: var(--da-font-sm);
  color: var(--da-text);
  word-break: break-all;
}

/* 键样本子面板：表头带条数，表格本身去掉外框（避免双线） */
.keys-panel {
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  overflow: hidden;
}

.keys-panel__head {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  padding: 5px var(--da-space-3);
  border-bottom: 1px solid var(--da-border);
  background: var(--da-surface-2);
}

.keys-panel__title {
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.keys-panel__hint {
  color: var(--da-text-faint);
  font-size: var(--da-font-2xs);
}

.keys-table.keys-table {
  border: none;
}

/* 键是这张表的身份，用墨色；行值只是证据副本，弱一档 */
.key-cell {
  color: var(--da-text-strong);
  font-weight: var(--da-weight-semibold);
}

.key-cells {
  color: var(--da-text-muted);
  overflow-wrap: anywhere;
}

.actions {
  margin-top: var(--da-space-1);
  padding-top: var(--da-space-2);
  border-top: 1px solid var(--da-border);
}
</style>
