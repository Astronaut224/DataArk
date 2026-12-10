/** GET /api/v1/health 的业务数据（统一响应包装见 types/api.ts）。 */
export interface HealthData {
  /** T001 只区分 UP（进程可用）；外部依赖状态在后续里程碑引入 */
  status: 'UP' | 'DOWN'
  application: string
  version: string
  /** 当前激活的 Spring profile；未显式指定时为 default */
  profile: string
  javaVersion: string
  /** ISO-8601 UTC 时间 */
  startedAt: string
  uptimeSeconds: number
  /**
   * 构建可追溯性（后端 0.2.10 起返回）：
   * `commit` 为打包时的代码提交（未注入时为 `unknown`），`buildTime` 为构建时间。
   *
   * 用可选字段：老后端不返回它们，页面只是少两行事实，不能因此渲染出 `undefined`。
   */
  commit?: string
  buildTime?: string
}
