import type { FlinkSqlExpression, FlinkSqlExpressionType } from '@/types/flinkSql'

/**
 * 将服务端保存的表达式 AST 格式化为与渲染器同形的只读展示文本。
 *
 * <p>仅用于快照/版本详情的可读展示，不参与校验或执行；校验与执行 SQL
 * 始终由服务端从查询模型重新渲染。
 */
export function formatFlinkSqlExpression(expression?: FlinkSqlExpression | null): string {
  if (!expression) return '—'
  const node = expression
  switch (node.kind) {
    case 'COLUMN':
      if (!node.alias || !node.column) return '—'
      return `${quote(node.alias)}.${quote(node.column)}`
    case 'LITERAL':
      return formatLiteral(node)
    case 'UNARY':
      return `(${node.unaryOp === 'NOT' ? 'NOT ' : '-'}${formatFlinkSqlExpression(node.left)})`
    case 'BINARY':
      return `(${formatFlinkSqlExpression(node.left)} ${binaryOperator(node.binaryOp)} ${formatFlinkSqlExpression(node.right)})`
    case 'IS_NULL':
      return `(${formatFlinkSqlExpression(node.left)}${node.negated ? ' IS NOT NULL' : ' IS NULL'})`
    case 'CASE': {
      const branches = (node.whens ?? [])
        .map(
          (when) =>
            ` WHEN ${formatFlinkSqlExpression(when.condition)} THEN ${formatFlinkSqlExpression(when.result)}`,
        )
        .join('')
      const fallback = node.elseExpression
        ? ` ELSE ${formatFlinkSqlExpression(node.elseExpression)}`
        : ''
      return `(CASE${branches}${fallback} END)`
    }
    case 'CAST':
      return `CAST(${formatFlinkSqlExpression(node.left)} AS ${formatType(node.castType)})`
    default:
      return '—'
  }
}

function formatLiteral(node: FlinkSqlExpression): string {
  switch (node.literalKind) {
    case 'NULL':
      return 'NULL'
    case 'NUMBER':
      return node.literalValue ?? '—'
    case 'STRING':
      return `'${(node.literalValue ?? '').replace(/'/g, "''")}'`
    case 'BOOLEAN':
      return node.literalValue?.toLowerCase() === 'true' ? 'TRUE' : 'FALSE'
    default:
      return '—'
  }
}

function formatType(type?: FlinkSqlExpressionType | null): string {
  if (!type) return 'UNKNOWN'
  switch (type.kind) {
    case 'INT':
      return 'INT'
    case 'BIGINT':
      return 'BIGINT'
    case 'DECIMAL':
      return `DECIMAL(${type.precision},${type.scale})`
    case 'VARCHAR':
      return `VARCHAR(${type.length})`
    case 'BOOLEAN':
      return 'BOOLEAN'
    default:
      return 'UNKNOWN'
  }
}

function binaryOperator(operator: FlinkSqlExpression['binaryOp']): string {
  switch (operator) {
    case 'ADD':
      return '+'
    case 'SUBTRACT':
      return '-'
    case 'MULTIPLY':
      return '*'
    case 'DIVIDE':
      return '/'
    case 'EQ':
      return '='
    case 'NE':
      return '<>'
    case 'LT':
      return '<'
    case 'LTE':
      return '<='
    case 'GT':
      return '>'
    case 'GTE':
      return '>='
    case 'AND':
      return 'AND'
    case 'OR':
      return 'OR'
    default:
      return '?'
  }
}

function quote(identifier: string): string {
  return `\`${identifier.replace(/`/g, '``')}\``
}
