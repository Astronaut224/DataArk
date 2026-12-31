/**
 * 运维中心 → 功能开关（ADR-0066）。
 *
 * 开关是**运行时**能力闸门：修改后下一次请求立即生效，无需重启；
 * 与配置默认值不同的写入会落库，改回默认值则删除覆盖、重新跟随配置文件。
 */
export interface FeatureSwitchView {
  /** 稳定英文键（如 flink-sql），PUT 时作为路径参数。 */
  key: string
  /** 界面名称（服务端为唯一真源）。 */
  name: string
  /** 开启后能做什么。 */
  description: string
  /** 关闭后的影响边界（是否影响已运行作业等）。 */
  effectHint: string
  /** 当前生效值。 */
  enabled: boolean
  /** 配置文件里的默认值。 */
  defaultEnabled: boolean
  /** 是否存在与默认值不同的库覆盖。 */
  overridden: boolean
  /** 最近一次覆盖写入人；跟随默认时为 null。 */
  updatedBy: string | null
  /** 最近一次覆盖写入时间（ISO-8601）；跟随默认时为 null。 */
  updatedAt: string | null
}
