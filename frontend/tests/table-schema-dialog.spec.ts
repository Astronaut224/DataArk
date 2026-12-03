import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as metadataApi from '@/api/metadata'
import TableSchemaDialog from '@/components/TableSchemaDialog.vue'
import type { DataSource } from '@/types/datasource'

vi.mock('@/api/metadata', () => ({
  listTables: vi.fn(),
  readTableSchema: vi.fn(),
}))

const listTablesMock = vi.mocked(metadataApi.listTables)
const readSchemaMock = vi.mocked(metadataApi.readTableSchema)

const datasource: DataSource = {
  id: 'ds_1',
  name: '业务库',
  type: 'MYSQL',
  host: '127.0.0.1',
  port: 3306,
  database: 'demo',
  username: 'reader',
  status: 'UP',
  configVersion: 1,
  createdAt: '2026-11-24T00:00:00Z',
  updatedAt: '2026-11-24T00:00:00Z',
  secretConfigured: true,
}

const mysqlSchema = {
  database: 'demo',
  table: 'orders',
  tableType: 'BASE TABLE',
  tableComment: '订单表',
  engine: 'InnoDB',
  columns: [
    { name: 'id', dataType: 'bigint', nullable: false, columnKey: 'PRI', comment: '主键', position: 1 },
    { name: 'amount', dataType: 'decimal(10,2)', nullable: true, defaultValue: '0.00', columnKey: '', comment: '金额', position: 2 },
  ],
  indexes: [{ name: 'PRIMARY', unique: true, columns: ['id'] }],
  truncated: false,
}

const dorisSchema = {
  database: 'analysis',
  table: 'tbl_detailmasterlog',
  tableType: 'BASE TABLE',
  engine: 'OLAP',
  columns: [
    { name: 'STRCALLSERIALNO', dataType: 'varchar(64)', nullable: false, columnKey: '', comment: '', position: 1 },
  ],
  indexes: [],
  keyModel: {
    type: 'UNIQUE',
    keyColumns: ['STRCALLSERIALNO', 'DTCALLSTARTTIME'],
    distributionColumns: ['STRCALLSERIALNO'],
    buckets: 10,
    replicationNum: 1,
  },
  ddl: 'CREATE TABLE ... UNIQUE KEY(`STRCALLSERIALNO`)',
  truncated: false,
}

function render() {
  return mount(TableSchemaDialog, {
    props: { modelValue: true, datasource },
    global: { plugins: [ElementPlus] },
  })
}

describe('TableSchemaDialog', () => {
  beforeEach(() => {
    listTablesMock.mockReset()
    readSchemaMock.mockReset()
  })

  it('打开后加载表列表并自动选中第一张表', async () => {
    listTablesMock.mockResolvedValue([
      { name: 'orders', type: 'BASE TABLE', comment: '订单表' },
      { name: 'users', type: 'BASE TABLE' },
    ])
    readSchemaMock.mockResolvedValue(mysqlSchema)

    const wrapper = render()
    await flushPromises()

    expect(listTablesMock).toHaveBeenCalledWith('ds_1')
    expect(readSchemaMock).toHaveBeenCalledWith('ds_1', 'orders')
    expect(wrapper.get('[data-test="schema-table-name"]').text()).toBe('orders')
    expect(wrapper.text()).toContain('bigint')
    expect(wrapper.text()).toContain('PRI')
    expect(wrapper.text()).toContain('订单表')
  })

  it('打开后优先选中普通表而不是视图', async () => {
    listTablesMock.mockResolvedValue([
      { name: 'order_summary', type: 'VIEW' },
      { name: 'orders', type: 'BASE TABLE' },
    ])
    readSchemaMock.mockResolvedValue(mysqlSchema)

    render()
    await flushPromises()

    expect(readSchemaMock).toHaveBeenCalledWith('ds_1', 'orders')
  })

  it('切换表时按表名重新读取结构', async () => {
    listTablesMock.mockResolvedValue([
      { name: 'orders', type: 'BASE TABLE' },
      { name: 'users', type: 'BASE TABLE' },
    ])
    readSchemaMock.mockResolvedValue(mysqlSchema)

    const wrapper = render()
    await flushPromises()
    readSchemaMock.mockClear()

    const rows = wrapper.findAll('[data-test="schema-tables"] .el-table__row')
    await rows[1].trigger('click')
    await flushPromises()

    expect(readSchemaMock).toHaveBeenCalledWith('ds_1', 'users')
  })

  it('Doris 表展示 Key 模型、分桶与风险提示', async () => {
    listTablesMock.mockResolvedValue([{ name: 'tbl_detailmasterlog', type: 'BASE TABLE' }])
    readSchemaMock.mockResolvedValue(dorisSchema)

    const wrapper = render()
    await flushPromises()

    const keyModel = wrapper.get('[data-test="schema-key-model"]').text()
    expect(keyModel).toContain('UNIQUE KEY')
    expect(keyModel).toContain('STRCALLSERIALNO, DTCALLSTARTTIME')
    expect(keyModel).toContain('10 buckets')
    expect(keyModel).toContain('旧版本可能覆盖较新版本')
  })

  it('表列表读取失败时展示错误，不显示空白成功页', async () => {
    listTablesMock.mockRejectedValue(new Error('读取元数据失败：端口不可达或被拒绝'))

    const wrapper = render()
    await flushPromises()

    expect(wrapper.get('[data-test="schema-tables-error"]').text()).toContain('端口不可达')
  })

  it('搜索关键字按表名与注释过滤', async () => {
    listTablesMock.mockResolvedValue([
      { name: 'orders', type: 'BASE TABLE', comment: '订单表' },
      { name: 'users', type: 'BASE TABLE', comment: '用户表' },
    ])
    readSchemaMock.mockResolvedValue(mysqlSchema)

    const wrapper = render()
    await flushPromises()

    await wrapper.get('[data-test="schema-search"]').setValue('用户')
    await flushPromises()

    const rows = wrapper.findAll('[data-test="schema-tables"] .el-table__row')
    expect(rows).toHaveLength(1)
    expect(rows[0].text()).toContain('users')
  })
})
