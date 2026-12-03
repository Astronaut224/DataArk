import { AxiosError } from 'axios'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { http } from '@/api/http'
import { fetchHealth } from '@/api/health'

vi.mock('@/api/http', () => ({
  http: { get: vi.fn() },
}))

const upEnvelope = {
  code: 'OK',
  message: 'ok',
  traceId: 'trace-0001',
  data: {
    status: 'UP' as const,
    application: 'dataark-server',
    version: '0.1.0',
    profile: 'test',
    javaVersion: '21.0.11',
    startedAt: '2026-11-23T11:00:00Z',
    uptimeSeconds: 12,
  },
}

describe('fetchHealth', () => {
  const get = vi.mocked(http.get)

  beforeEach(() => {
    get.mockReset()
  })

  it('成功时返回后端真实负载', async () => {
    get.mockResolvedValue({ status: 200, data: upEnvelope } as never)

    const result = await fetchHealth()

    expect(get).toHaveBeenCalledWith('/v1/health')
    expect(result.data.status).toBe('UP')
    expect(result.data.application).toBe('dataark-server')
    expect(result.traceId).toBe('trace-0001')
  })

  it('契约漂移（缺少 data）时报 contract 错误，而不是当作健康', async () => {
    get.mockResolvedValue({ status: 200, data: { code: 'OK', message: 'ok', traceId: 't' } } as never)

    await expect(fetchHealth()).rejects.toMatchObject({ kind: 'contract' })
  })

  it('业务码非 OK 时同样拒绝', async () => {
    get.mockResolvedValue({ status: 200, data: { ...upEnvelope, code: 'INTERNAL_ERROR' } } as never)

    await expect(fetchHealth()).rejects.toMatchObject({ kind: 'contract' })
  })

  it('超时映射为可读提示', async () => {
    get.mockRejectedValue(new AxiosError('timeout of 8000ms exceeded', 'ECONNABORTED'))

    await expect(fetchHealth()).rejects.toMatchObject({ kind: 'timeout' })
  })

  it('后端未启动（无响应）提示检查服务', async () => {
    get.mockRejectedValue(new AxiosError('Network Error'))

    await expect(fetchHealth()).rejects.toMatchObject({ kind: 'network' })
  })

  it('HTTP 5xx 携带状态码', async () => {
    get.mockRejectedValue(
      new AxiosError('Request failed', 'ERR_BAD_RESPONSE', undefined, undefined, {
        status: 503,
        data: {},
      } as never),
    )

    await expect(fetchHealth()).rejects.toMatchObject({ kind: 'http', status: 503 })
  })
})
