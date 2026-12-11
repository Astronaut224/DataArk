import type { EtlTableConfig } from '@/types/etl'

/**
 * ETL 是否进入保存请求。
 *
 * 为什么单独抽一个纯函数：这是**向下兼容的关键判定**，需要能被单测直接钉住——
 * 旧任务只要点一次保存，快照里就不该凭空多出 ETL 字段。
 *
 * 规则：
 * - 关闭 ETL → 两个字段都不出现（`undefined` 会被 JSON 序列化丢掉）；
 * - 开启但该表没配任何内容 → 也不写该表的 `etl`（避免产生无意义的空配置）；
 * - 空配置判定与后端一致：没有计算列且没有过滤条件即为空。
 */
export function etlPayloadOf(
  enabled: boolean,
  etl: EtlTableConfig | undefined,
): { etlEnabled?: boolean; etl?: EtlTableConfig } {
  if (!enabled) {
    return {}
  }
  if (!etl || isEmptyEtl(etl)) {
    // 打开了总开关但该表没配内容：只保留开关，不写空对象
    return { etlEnabled: true }
  }
  return { etlEnabled: true, etl }
}

/** 空配置判定（与后端 `EtlTableConfig.isEmpty()` 对齐）。 */
export function isEmptyEtl(etl: EtlTableConfig): boolean {
  const hasColumns = (etl.computedColumns?.length ?? 0) > 0
  return !hasColumns && !etl.filter
}

/** 过滤条件是否与上一版本不同（用于"改过滤有残留风险"的提示）。 */
export function filterChanged(
  previousExpression: unknown,
  currentExpression: unknown,
): boolean {
  if (!previousExpression && !currentExpression) {
    return false
  }
  if (!previousExpression || !currentExpression) {
    return true
  }
  return JSON.stringify(previousExpression) !== JSON.stringify(currentExpression)
}
