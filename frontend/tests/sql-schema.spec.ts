import { describe, expect, it } from 'vitest'
import { buildSqlNamespace, extractTableNames, MAX_AUTO_LOADED_TABLES } from '@/utils/sqlSchema'

/**
 * SQL 补全 schema 的纯函数测试。
 *
 * 补全"提示得准不准"这件事，本质是字符串解析：哪些表出现在 FROM/JOIN、表有哪些列。
 * 把它测在这里，就不必为了验证提示而依赖 DOM 或编辑器内部状态。
 */
describe('extractTableNames', () => {
  it('提取 FROM / JOIN 后的表名并去重', () => {
    const sql = 'SELECT * FROM orders o JOIN users u ON o.uid = u.id JOIN orders o2 ON 1=1'
    expect(extractTableNames(sql)).toEqual(['orders', 'users'])
  })

  it('大小写与反引号/双引号包裹都能识别', () => {
    expect(extractTableNames('select * from `orders`')).toEqual(['orders'])
    expect(extractTableNames('SELECT * FROM "users"')).toEqual(['users'])
    expect(extractTableNames('SELECT * FROM\n  Orders')).toEqual(['Orders'])
  })

  it('子查询不猜别名（宁可少提示，也不去问不存在的表）', () => {
    expect(extractTableNames('SELECT * FROM (SELECT 1 FROM users) t')).toEqual(['users'])
  })

  it('schema.table 只取表名部分（含反引号包裹的多段写法）', () => {
    expect(extractTableNames('SELECT * FROM ark_demo.orders')).toEqual(['orders'])
    expect(extractTableNames('SELECT * FROM `ark_demo`.`orders`')).toEqual(['orders'])
    expect(extractTableNames('SELECT * FROM ark_demo."orders"')).toEqual(['orders'])
  })

  it('最多返回约定数量，避免一条 SQL 预加载十几张表', () => {
    const sql = 'FROM t1 JOIN t2 JOIN t3 JOIN t4 JOIN t5'
    expect(extractTableNames(sql)).toHaveLength(MAX_AUTO_LOADED_TABLES)
  })

  it('没有 FROM 时返回空', () => {
    expect(extractTableNames('SELECT 1')).toEqual([])
  })
})

describe('buildSqlNamespace', () => {
  it('表名即使没有列也要出现（至少能提示表名）', () => {
    const namespace = buildSqlNamespace(['orders', 'users'], { orders: ['id', 'user_name'] })
    expect(namespace.orders).toEqual(['id', 'user_name'])
    expect(namespace.users).toEqual([])
  })

  it('已加载列但不在表列表里的表也保留（切数据源时表列表可能还没刷新）', () => {
    const namespace = buildSqlNamespace(['orders'], { legacy: ['id'] })
    expect(namespace.legacy).toEqual(['id'])
  })
})
