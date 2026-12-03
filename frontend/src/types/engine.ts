/**
 * 引擎准入策略（ADR-0041）。
 *
 * 这里的值**只影响平台自己的准入门槛**：平台最多用多少 slot、内存余量下限、
 * 什么时候排队、单任务并行度上限。
 * 集群里真实有多少 slot 是 Flink 部署期决定的，平台改不了——所以本页刻意把
 * 「策略」与「实际容量」放在一起展示，避免让人误以为调大上限就能多出 slot。
 */

/** 界面上可配的六项。 */
export interface EngineSettingsValues {
  /** 平台可用 slot 上限；null = 不限。 */
  slotBudget: number | null
  /** 准入要求的内存余量下限（MiB），0 = 不按内存限制。 */
  minFreeMemoryMb: number
  /** slot 不足时是否排队。 */
  queueEnabled: boolean
  /** 排队推进的节流间隔（秒）。 */
  queueIntervalSeconds: number
  /** 排队超时（秒），0 = 不超时。 */
  queueTimeoutSeconds: number
  /** 单任务并行度上限。 */
  maxParallelismPerTask: number
}

/** 生效值 + 默认值 + 被改过的项。 */
export interface EngineSettingsView extends EngineSettingsValues {
  /** 有覆盖行的配置键（其余项跟随 application.yml）。 */
  overridden: string[]
  /** application.yml 里的默认值，供「原本是多少」与恢复默认使用。 */
  defaults: EngineSettingsValues
}

/** 提交体：全量语义，与默认值相同的项会被后端自动删除覆盖。 */
export type EngineSettingsPayload = EngineSettingsValues

/** 配置键 → 界面文案。与后端 `engine_setting.setting_key` 一一对应。 */
export const ENGINE_SETTING_LABELS: Record<string, string> = {
  'slot-budget': '平台 slot 上限',
  'min-free-memory-mb': '内存余量下限',
  'queue-enabled': '排队开关',
  'queue-interval-seconds': '排队推进间隔',
  'queue-timeout-seconds': '排队超时',
  'max-parallelism-per-task': '单任务并行度上限',
}
