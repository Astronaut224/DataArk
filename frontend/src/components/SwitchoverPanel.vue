<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElAlert, ElButton, ElInputNumber, ElTag } from 'element-plus'
import { useAutoRefresh } from '@/composables/useAutoRefresh'
import {
  cancelSwitchover,
  confirmSwitchover,
  createSwitchover,
  listSwitchovers,
} from '@/api/switchover'
import { confirmDanger, errorMessage, notifyError, notifySuccess } from '@/utils/feedback'
import type { SyncTask } from '@/types/task'
import {
  SWITCHOVER_STATUS_LABEL,
  SWITCHOVER_STATUS_TAG,
  canCancelSwitchover,
  canConfirmSwitchover,
  needsAttention,
  type SwitchoverStatus,
  type SwitchoverView,
} from '@/types/switchover'

/**
 * 配置升级「先起后停」切换（B04）。
 *
 * 界面的职责不是"提供按钮"，而是**让两个危险动作看起来危险**：
 *   - 创建只落 PENDING（不启动任何作业），文案必须说清"还没开始"；
 *   - 确认才启动新版本（会与旧作业双跑，资源翻倍）；
 *   - `DRAINING_OLD` 之后没有取消按钮（取消 = 两个作业都停 = 断流）；
 *   - `FAILED` 用红色告警并要求人工——这是唯一"两个作业可能同时在写"的状态。
 */
const props = defineProps<{
  task: SyncTask | null
  visible: boolean
}>()

const emit = defineEmits<{ changed: [] }>()

const switchovers = ref<SwitchoverView[]>([])
const busy = ref(false)
const showForm = ref(false)
const settleSeconds = ref(120)

/** 当前切换：优先取进行中的，否则展示最近一条（历史可见）。 */
const current = computed<SwitchoverView | null>(
  () => switchovers.value.find((item) => item.active) ?? switchovers.value[0] ?? null,
)

const isRunningBoth = computed(() => current.value?.status === 'RUNNING_BOTH')
const isAborted = computed(() => current.value?.status === 'ABORTED')
const isFailed = computed(() => needsAttention(current.value))

/**
 * 状态机步骤条（**纯展示**）。
 *
 * <p>为什么加这个：原来状态只有一枚 el-tag，用户看得到"现在在哪一步"，看不到"后面还有几步"。
 * 而「DRAINING_OLD 之后不能取消」这条规则，恰恰要放在流程位置上才讲得通
 * ——单独一句"不能取消"看起来像产品藏了按钮，画成第 4 步就一眼明白取消的窗口已经过了。
 *
 * <p>它不参与任何判定：可确认/可取消仍由 `canConfirmSwitchover` / `canCancelSwitchover` 决定。
 */
const STEP_FLOW: readonly SwitchoverStatus[] = [
  'PENDING',
  'STARTING_NEW',
  'RUNNING_BOTH',
  'DRAINING_OLD',
  'SUCCEEDED',
]

/** 当前处在第几步；ABORTED / FAILED 是流程外的落点，返回 -1（不点亮任何一步，只由告警说明）。 */
const stageIndex = computed(() =>
  current.value ? STEP_FLOW.indexOf(current.value.status) : -1,
)

/**
 * 时间戳只做展示：服务端给 ISO 字符串，直接切片比 toLocaleString 稳定
 * （后者随运行环境时区变化，运维看审计时间时不该出现"换了台机器时间就变了"）。
 */
function displayTime(value?: string): string {
  return value ? value.replace('T', ' ').slice(0, 19) : '—'
}

watch(
  () => props.visible,
  async (open) => {
    if (open) {
      showForm.value = false
      await load()
    }
  },
  // 弹窗可能在"已打开"状态下才挂载（父组件 v-if），此时不会触发变更 → 必须立即加载一次
  { immediate: true },
)

async function load() {
  if (!props.task) {
    switchovers.value = []
    return
  }
  try {
    const list = await listSwitchovers(props.task.id)
    // 守卫：接口异常/旧后端没有该端点时，不能让整个运行弹窗崩掉
    switchovers.value = Array.isArray(list) ? list : []
  } catch {
    switchovers.value = []
  }
}

/**
 * 切换进行中自动跟随（V0.4）。
 *
 * <p>切换状态由平台 10 秒一轮的调度器推进（RUNNING_BOTH → DRAINING_OLD → SUCCEEDED），
 * 过去界面只在打开时读一次，用户必须反复关开弹窗才能看到进展——而这是一个
 * **"两个作业可能同时在写"的危险窗口**，状态越晚看到越糟糕。
 *
 * <p>只在 `active`（服务端算好的字段）为真时轮询；终态立即停。
 */
const switchoverActive = computed(() => Boolean(props.visible && current.value?.active))

useAutoRefresh({
  intervalMs: 3000,
  enabled: switchoverActive,
  // load() 内部已做"端点不存在/接口异常"的守卫，这里不再额外抛错
  run: () => load(),
  storageKey: 'dataark.auto.switchover',
})

async function onCreate() {
  if (!props.task) {
    return
  }
  const seconds = Number(settleSeconds.value)
  if (!Number.isFinite(seconds) || seconds <= 0) {
    notifyError('稳定时长必须是正整数秒')
    return
  }
  busy.value = true
  try {
    await createSwitchover(props.task.id, { settleSeconds: Math.round(seconds) })
    notifySuccess('切换已创建（待确认）：确认后才会启动新版本')
    showForm.value = false
    await load()
  } catch (error) {
    notifyError(errorMessage(error, '创建切换失败'))
  } finally {
    busy.value = false
  }
}

async function onConfirm() {
  const view = current.value
  if (!view) {
    return
  }
  const ok = await confirmDanger(
    `将启动版本 v${view.taskVersion} 的新作业，并与旧作业同时运行 ${view.settleSeconds} 秒。`
      + '双跑期间集群资源与该表写入量翻倍；确认后不能中止（否则会断流）。',
    '确认启动新版本？',
  )
  if (!ok) {
    return
  }
  busy.value = true
  try {
    const result = await confirmSwitchover(view.id)
    notifySuccess(`已确认：${SWITCHOVER_STATUS_LABEL[result.status]}`)
    await load()
    emit('changed')
  } catch (error) {
    notifyError(errorMessage(error, '确认切换失败'))
  } finally {
    busy.value = false
  }
}

async function onCancel() {
  const view = current.value
  if (!view) {
    return
  }
  busy.value = true
  try {
    await cancelSwitchover(view.id)
    notifySuccess('已请求取消：将停止新作业，旧作业继续同步')
    await load()
    emit('changed')
  } catch (error) {
    notifyError(errorMessage(error, '取消切换失败'))
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="switchover" data-test="switchover-panel">
    <div class="head">
      <strong>配置升级切换（先起后停）</strong>
      <span class="hint">新版本先起、旧作业继续跑；确认后才会启动第二个作业，因此升级期间不停同步</span>
      <el-button
        v-if="!showForm && !current?.active"
        size="small"
        type="primary"
        data-test="sw-new"
        @click="showForm = true"
      >
        新建切换
      </el-button>
    </div>

    <!-- 新建：只落 PENDING -->
    <div v-if="showForm" class="form" data-test="sw-form">
      <span class="label">稳定时长（秒）</span>
      <el-input-number
        v-model="settleSeconds"
        :min="1"
        :max="3600"
        size="small"
        data-test="sw-settle"
      />
      <el-button size="small" type="primary" :loading="busy" data-test="sw-submit" @click="onCreate">
        创建（待确认）
      </el-button>
      <el-button size="small" data-test="sw-form-cancel" @click="showForm = false">取消</el-button>
      <div class="hint note">
        <!-- 原文这里写的是 Markdown 的 **…**，模板不会解析，界面上真的显示成两个星号——顺手改成 strong -->
        创建不会启动作业。需要<strong>任务已配置 sequence 列</strong>（否则两个作业并发写会让旧值覆盖新值）。
      </div>
    </div>

    <!-- 当前切换 -->
    <div v-if="current" class="current" data-test="sw-current">
      <div class="current-head">
        <el-tag
          :type="SWITCHOVER_STATUS_TAG[current.status as SwitchoverStatus]"
          size="small"
          :data-test="`sw-status-${current.status}`"
        >
          {{ SWITCHOVER_STATUS_LABEL[current.status as SwitchoverStatus] }}
        </el-tag>
        <span class="mono id">{{ current.id }}</span>
        <span class="hint">v 目标版本 {{ current.taskVersion }} · 旧 run {{ current.previousRunId }}</span>

        <el-button
          v-if="canConfirmSwitchover(current)"
          size="small"
          type="danger"
          :loading="busy"
          data-test="sw-confirm"
          @click="onConfirm"
        >
          确认启动新版本（将与旧作业双跑）
        </el-button>
        <el-button
          v-if="canCancelSwitchover(current)"
          size="small"
          :loading="busy"
          data-test="sw-cancel"
          @click="onCancel"
        >
          取消切换
        </el-button>
      </div>

      <!--
        步骤条：把服务端状态机画成 5 步，让「后面还会发生什么」不再需要读文档。
        状态码本身用等宽字显示，旁边的 tag 仍有中文全称，两者互补而不是重复。
      -->
      <ol class="steps" :class="{ 'is-halted': stageIndex < 0 }">
        <li
          v-for="(state, index) in STEP_FLOW"
          :key="state"
          class="step"
          :class="{
            'is-done': stageIndex > index,
            'is-active': stageIndex === index,
            'is-locked': state === 'DRAINING_OLD' && stageIndex === index,
          }"
        >
          <span class="step-dot" />
          <span class="step-name">{{ state }}</span>
          <span v-if="index === stageIndex" class="step-time">{{ displayTime(current.updatedAt) }}</span>
        </li>
      </ol>
      <div class="steps-meta">
        <span class="hint">创建 {{ displayTime(current.createdAt) }}</span>
        <span v-if="current.settleUntil" class="hint">稳定窗口至 {{ displayTime(current.settleUntil) }}</span>
        <span v-if="current.finishedAt" class="hint">结束 {{ displayTime(current.finishedAt) }}</span>
      </div>

      <!--
        取消按钮此时**故意不存在**：取消会把两个作业都停掉。
        提示做成带危险色左刻度的小条，而不是一行灰字——它是这一步唯一的"为什么没有按钮"的解释。
      -->
      <div v-if="current.status === 'DRAINING_OLD'" class="lock-note" data-test="sw-no-cancel">
        旧作业已在停止中，此时不能取消（取消会让两个作业都停下）
      </div>
    </div>

    <el-alert
      v-if="isRunningBoth"
      class="tip"
      type="warning"
      :closable="false"
      show-icon
      data-test="sw-tip-both"
      title="两个作业同时在跑：集群资源与该表写入量翻倍；未到稳定时间不会停旧作业"
    />
    <el-alert
      v-if="isAborted"
      class="tip"
      type="info"
      :closable="false"
      show-icon
      :title="`切换已中止，旧作业仍在同步：${current?.message ?? ''}`"
      data-test="sw-tip-aborted"
    />
    <el-alert
      v-if="isFailed"
      class="tip"
      type="error"
      :closable="false"
      show-icon
      :title="`切换失败：两个作业可能同时在写同一张表，请人工确认后处理。${current?.message ?? ''}`"
      data-test="sw-tip-failed"
    />
    <div v-if="current?.message && !isAborted && !isFailed" class="hint message" data-test="sw-message">
      {{ current.message }}
    </div>
  </div>
</template>

<style scoped>
/* 区块用一条发丝线与上方内容分开（原来是 --el-border-color-lighter，暗色下几乎消失） */
.switchover {
  margin-top: var(--da-space-3);
  padding-top: var(--da-space-3);
  border-top: 1px solid var(--da-border);
}

.head {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

.head strong {
  font-size: var(--da-font-base);
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.hint {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.form {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
  margin-top: var(--da-space-2);
  padding: var(--da-space-2) var(--da-space-3);
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-surface-2);
}

.label {
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
}

.note {
  flex-basis: 100%;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.note strong {
  color: var(--da-text-strong);
  font-weight: var(--da-weight-semibold);
}

.current {
  margin-top: var(--da-space-3);
}

.current-head {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

.mono {
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
}

.id {
  color: var(--da-text-muted);
}

/*
 * ── 状态机步骤条 ─────────────────────────────────────────────
 * 五步等宽，圆点 + 状态码 + （仅当前步）时间。
 * 轨道用一条 1px 线而不是"箭头/色块"：它只是位置标尺，不该比状态本身更显眼。
 */
.steps {
  display: flex;
  align-items: flex-start;
  margin: var(--da-space-3) 0 0;
  padding: var(--da-space-2) var(--da-space-3) 0;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-surface-2);
  list-style: none;
  overflow-x: auto;
}

.step {
  position: relative;
  flex: 1 1 0;
  /* 下限保证窄弹窗里不会把状态码挤成一列竖字 */
  min-width: 84px;
  padding: 20px var(--da-space-2) 0 0;
}

/* 轨道：最后一步不向右延伸，视觉上收在终点而不是飘出去 */
.step::before {
  content: '';
  position: absolute;
  left: 0;
  right: 0;
  top: 9px;
  height: 1px;
  background: var(--da-border-strong);
}

.step:last-child::before {
  right: calc(100% - 5px);
}

.step-dot {
  position: absolute;
  left: 0;
  top: 5px;
  width: 9px;
  height: 9px;
  border-radius: 50%;
  background: var(--da-surface);
  box-shadow: inset 0 0 0 1px var(--da-border-strong);
}

/* 已走过的步：实心但用成功色（"这段已经安全过去了"），不是琥珀 */
.step.is-done .step-dot {
  background: var(--da-success);
  box-shadow: none;
}

/* 当前步：琥珀点 + 一圈极浅琥珀，全站唯一的"你现在在这里" */
.step.is-active .step-dot {
  background: var(--da-accent);
  box-shadow: 0 0 0 3px var(--da-accent-soft);
}

/*
 * 停在 DRAINING_OLD：这一步是"取消窗口已关闭"的边界，
 * 用警示色而不是琥珀，让"不能取消"这件事在步骤条上就看得见（不只靠下面那行提示）。
 */
.step.is-locked .step-dot {
  background: var(--da-warning);
  box-shadow: 0 0 0 3px var(--da-warning-soft);
}

/* ABORTED / FAILED 落在流程之外：整条轨道退成最浅一级，避免假装"停在第 N 步" */
.steps.is-halted .step::before {
  background: var(--da-border);
}

.step-name {
  display: block;
  font-family: var(--da-font-mono);
  font-size: var(--da-font-2xs);
  letter-spacing: 0.02em;
  color: var(--da-text-faint);
  white-space: nowrap;
}

.step.is-done .step-name {
  color: var(--da-text-muted);
}

.step.is-active .step-name {
  color: var(--da-text-strong);
  font-weight: var(--da-weight-semibold);
}

.step-time {
  display: block;
  margin-top: 1px;
  font-family: var(--da-font-mono);
  font-size: var(--da-font-2xs);
  font-variant-numeric: tabular-nums;
  color: var(--da-text-faint);
  white-space: nowrap;
}

.steps-meta {
  display: flex;
  align-items: center;
  gap: var(--da-space-3);
  flex-wrap: wrap;
  margin-top: var(--da-space-1);
}

/* 「不能取消」的说明：危险色左刻度 + 浅底，和普通灰字提示区分开 */
.lock-note {
  margin-top: var(--da-space-2);
  padding: 5px var(--da-space-2) 5px var(--da-space-3);
  border-left: 2px solid var(--da-danger);
  border-radius: 0 var(--da-radius-xs) var(--da-radius-xs) 0;
  background: var(--da-danger-soft);
  color: var(--da-danger);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.tip {
  margin-top: var(--da-space-2);
}

.message {
  margin-top: var(--da-space-1);
  word-break: break-all;
}
</style>
