import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, bindKbFiles, saveKbFileText, streamRagChat, uploadKbFileContent } from './api'
import { clearSession, setSession } from './auth'

function makeSseStream(chunks, { onCancel, onReleaseLock, failOnRead } = {}) {
  const encoder = new TextEncoder()
  let idx = 0
  return {
    getReader() {
      return {
        read() {
          if (failOnRead !== undefined && idx === failOnRead) {
            return Promise.reject(new Error('stream broken'))
          }
          if (idx >= chunks.length) {
            return Promise.resolve({ done: true, value: undefined })
          }
          const raw = chunks[idx++]
          const value = raw instanceof Uint8Array ? raw : encoder.encode(raw)
          return Promise.resolve({ done: false, value })
        },
        cancel: onCancel || vi.fn(() => Promise.resolve()),
        releaseLock: onReleaseLock || vi.fn(),
      }
    },
  }
}

describe('api.rag streamRagChat', () => {
  let fetchMock

  beforeEach(() => {
    clearSession({ notify: false })
    fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    clearSession({ notify: false })
  })

  it('携带 Bearer Token 与 Accept: text/event-stream 并按帧解析分块到达的 SSE 事件', async () => {
    setSession({ token: 'tok-rag', user: { id: 1, username: 'alice', role: 'USER' } })
    const onReleaseLock = vi.fn()
    fetchMock.mockResolvedValue({
      ok: true,
      status: 200,
      headers: new Headers({ 'Content-Type': 'text/event-stream' }),
      body: makeSseStream(
        [
          'event: session\ndata: {"sessionId":"s-1"}\n\n',
          'event: citations\ndata: [{"index":1,"kbId":"kb-1","fileId":"f-1","fileName":"doc.md"}]\n\nevent: del',
          'ta\ndata: {"content":"第一段"}\n\nevent: done\ndata: {"retrievalMode":"HYBRID"}\n\n',
        ],
        { onReleaseLock },
      ),
    })

    const received = []
    await streamRagChat(
      { query: '测试问题', kbIds: ['kb-1'], strictMode: true },
      { onEvent: (name, data) => received.push([name, data]) },
    )

    const [url, options] = fetchMock.mock.calls[0]
    expect(url).toBe('/api/rag/chat/stream')
    expect(options.headers.Authorization).toBe('Bearer tok-rag')
    expect(options.headers.Accept).toBe('text/event-stream')
    expect(onReleaseLock).toHaveBeenCalledTimes(1)
    expect(received).toEqual([
      ['session', { sessionId: 's-1' }],
      ['citations', [{ index: 1, kbId: 'kb-1', fileId: 'f-1', fileName: 'doc.md' }]],
      ['delta', { content: '第一段' }],
      ['done', { retrievalMode: 'HYBRID' }],
    ])
  })

  it('HTTP 200 返回 application/json 业务错误时抛出 ApiError', async () => {
    fetchMock.mockResolvedValue({
      ok: true,
      status: 200,
      headers: new Headers({ 'Content-Type': 'application/json;charset=UTF-8' }),
      json: () => Promise.resolve({ code: 10005, msg: '无权访问该知识库', data: null }),
    })

    const err = await streamRagChat({ query: 'hi', kbIds: ['kb-1'] }).catch((e) => e)
    expect(err).toBeInstanceOf(ApiError)
    expect(err.code).toBe(10005)
    expect(err.status).toBe(200)
    expect(err.message).toBe('无权访问该知识库')
  })

  it('按 SSE 规范仅剥离 data: 后至多 1 个前导空格，并在异常中断时取消并释放流锁', async () => {
    const onReleaseLock = vi.fn()
    fetchMock.mockResolvedValueOnce({
      ok: true,
      status: 200,
      headers: new Headers({ 'Content-Type': 'text/event-stream' }),
      body: makeSseStream(['event: delta\ndata:   indented text\n\n'], { onReleaseLock }),
    })

    const received = []
    await streamRagChat(
      { query: 'indent', kbIds: ['kb-1'] },
      { onEvent: (name, data) => received.push([name, data]) },
    )
    expect(received).toEqual([['delta', '  indented text']])
    expect(onReleaseLock).toHaveBeenCalledTimes(1)

    const onCancel = vi.fn(() => Promise.resolve())
    const onReleaseLock2 = vi.fn()
    fetchMock.mockResolvedValueOnce({
      ok: true,
      status: 200,
      headers: new Headers({ 'Content-Type': 'text/event-stream' }),
      body: makeSseStream(['event: delta\ndata: hi\n\n'], {
        failOnRead: 0,
        onCancel,
        onReleaseLock: onReleaseLock2,
      }),
    })

    await expect(streamRagChat({ query: 'err', kbIds: ['kb-1'] })).rejects.toThrow('stream broken')
    expect(onCancel).toHaveBeenCalledTimes(1)
    expect(onReleaseLock2).toHaveBeenCalledTimes(1)
  })

  it('saveKbFileText 支持可选 expectedFileHash，bindKbFiles 支持透传 signal', async () => {
    fetchMock.mockResolvedValue({
      ok: true,
      status: 200,
      headers: new Headers({ 'Content-Type': 'application/json' }),
      text: () => Promise.resolve(JSON.stringify({ code: 0, msg: 'ok', data: {} })),
    })

    await saveKbFileText('kb-1', 'f-1', 'new text', 'hash-123')
    expect(JSON.parse(fetchMock.mock.calls[0][1].body)).toEqual({
      content: 'new text',
      expectedFileHash: 'hash-123',
    })

    await saveKbFileText('kb-1', 'f-1', 'plain')
    expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toEqual({ content: 'plain' })

    const controller = new AbortController()
    await bindKbFiles('kb-1', { fileIds: ['f-1'] }, { signal: controller.signal })
    expect(fetchMock.mock.calls[2][1].signal).toBeDefined()
  })

  it('uploadKbFileContent 以流式 octet-stream PUT 上传并支持透传 expectedFileHash', async () => {
    fetchMock.mockResolvedValue({
      ok: true,
      status: 200,
      headers: new Headers({ 'Content-Type': 'application/json' }),
      text: () => Promise.resolve(JSON.stringify({ code: 0, msg: 'ok', data: { fileId: 'f-1' } })),
    })
    const file = new File(['pdf-bytes'], 'manual.pdf', { type: 'application/pdf' })

    await uploadKbFileContent('kb-1', 'f-1', file, 'hash-v1')

    const [url, options] = fetchMock.mock.calls[0]
    expect(url).toBe('/api/kb/kb-1/files/f-1/content?expectedFileHash=hash-v1')
    expect(options.method).toBe('PUT')
    expect(options.headers.get('Content-Type')).toBe('application/octet-stream')
    expect(options.body).toBe(file)
  })
})
