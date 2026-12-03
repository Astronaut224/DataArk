import { AxiosError } from 'axios'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { http } from '@/api/http'
import {
  createDataSource,
  deleteDataSource,
  listDataSources,
  testConnection,
  testStoredDataSource,
  updateDataSource,
} from '@/api/datasources'
import { ApiError } from '@/api/errors'

vi.mock('@/api/http', () => ({
  http: { get: vi.fn(), post: vi.fn(), put: vi.fn(), delete: vi.fn() },
}))

const dataSource = {
  id: 'ds_1',
  name: '业务库',
  type: 'MYSQL' as const,
  host: '127.0.0.1',
  port: 3306,
  username: 'reader',
  status: 'UNKNOWN' as const,
  configVersion: 1,
  createdAt: '2026-11-24T00:00:00Z',
  updatedAt: '2026-11-24T00:00:00Z',
  secretConfigured: true,
}

const payload = {
  name: '业务库',
  type: 'MYSQL' as const,
  host: '127.0.0.1',
  port: 3306,
  username: 'reader',
  password: 'p@ss',
}

const testResult = {
  success: true,
  summary: '连接测试通过（MySQL 8.0.36）',
  serverVersion: 'MySQL 8.0.36',
  steps: [{ name: 'TCP 连通性', status: 'PASS' as const, detail: 'ok', durationMs: 3 }],
  checkedAt: '2026-11-24T00:00:00Z',
}

const okEnvelope = (data: unknown) => ({ status: 200, data: { code: 'OK', message: 'ok', data, traceId: 't-1' } })

describe('datasources api', () => {
  const get = vi.mocked(http.get)
  const post = vi.mocked(http.post)
  const put = vi.mocked(http.put)
  const del = vi.mocked(http.delete)

  beforeEach(() => {
    get.mockReset()
    post.mockReset()
    put.mockReset()
    del.mockReset()
  })

  it('列表请求 /v1/datasources 并返回解包后的数组', async () => {
    get.mockResolvedValue(okEnvelope([dataSource]) as never)

    const result = await listDataSources()

    expect(get).toHaveBeenCalledWith('/v1/datasources')
    expect(result).toHaveLength(1)
    expect(result[0].name).toBe('业务库')
  })

  it('创建使用 POST 并提交表单负载', async () => {
    post.mockResolvedValue(okEnvelope(dataSource) as never)

    await createDataSource(payload)

    expect(post).toHaveBeenCalledWith('/v1/datasources', payload)
  })

  it('更新与删除对 ID 做 URL 编码', async () => {
    put.mockResolvedValue(okEnvelope(dataSource) as never)
    del.mockResolvedValue(okEnvelope(null) as never)

    await updateDataSource('ds/1', payload)
    await deleteDataSource('ds/1')

    expect(put).toHaveBeenCalledWith('/v1/datasources/ds%2F1', payload)
    expect(del).toHaveBeenCalledWith('/v1/datasources/ds%2F1')
  })

  it('临时试连调用 /test，测试已保存数据源调用 /{id}/test', async () => {
    post.mockResolvedValue(okEnvelope(testResult) as never)

    await testConnection(payload)
    expect(post).toHaveBeenNthCalledWith(1, '/v1/datasources/test', payload)

    await testStoredDataSource('ds_1')
    expect(post).toHaveBeenNthCalledWith(2, '/v1/datasources/ds_1/test', {})

    await testStoredDataSource('ds_1', 'override')
    expect(post).toHaveBeenNthCalledWith(3, '/v1/datasources/ds_1/test', { password: 'override' })
  })

  it('业务错误码透传为 ApiError（含字段错误）', async () => {
    post.mockRejectedValue(
      new AxiosError('Request failed', 'ERR_BAD_RESPONSE', undefined, undefined, {
        status: 400,
        data: {
          code: 'VALIDATION_FAILED',
          message: '请求参数校验失败',
          errors: { name: '名称不能为空' },
          traceId: 't-2',
        },
      } as never),
    )

    await expect(createDataSource(payload)).rejects.toMatchObject({
      kind: 'http',
      status: 400,
      code: 'VALIDATION_FAILED',
      fieldErrors: { name: '名称不能为空' },
    })
  })

  it('code 非 OK 但 HTTP 200 时按契约错误处理', async () => {
    get.mockResolvedValue({ status: 200, data: { code: 'INTERNAL_ERROR', message: '炸了' } } as never)

    await expect(listDataSources()).rejects.toBeInstanceOf(ApiError)
    await expect(listDataSources()).rejects.toMatchObject({ kind: 'contract', code: 'INTERNAL_ERROR' })
  })

  it('网络不可达映射为可读提示', async () => {
    get.mockRejectedValue(new AxiosError('Network Error'))

    await expect(listDataSources()).rejects.toMatchObject({ kind: 'network' })
  })
})
