import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('../lib/api', async (importOriginal) => ({
  ...(await importOriginal()),
  listFiles: vi.fn(),
  getStats: vi.fn(),
  createDownloadTicket: vi.fn(),
  initUpload: vi.fn(),
  uploadChunk: vi.fn(),
  completeUpload: vi.fn(),
  bindKbFiles: vi.fn(),
}))

import * as api from '../lib/api'
import { setSession } from '../lib/auth'
import { setStorageUser } from '../lib/storage'
import {
  addFiles,
  clearDownloadHistory,
  downloadFile,
  refreshFiles,
  refreshStats,
  resetWorkspace,
  resumeTask,
  state,
  updateFileQuery,
} from './uploader'

function deferred() {
  let resolve, reject
  const promise = new Promise((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}
const page = (name, current = 1, total = 1) => ({
  items: [{ fileId: name, fileName: name }],
  page: current,
  size: 10,
  total,
})
const file = { fileId: 'file-1', fileName: '报告.pdf', fileSize: 2048, status: 1 }

beforeEach(() => {
  vi.useFakeTimers()
  vi.clearAllMocks()
  resetWorkspace()
  state.toasts = []
  state.online = true
})
afterEach(() => {
  resetWorkspace()
  vi.clearAllTimers()
  vi.useRealTimers()
})

describe('文件列表请求', () => {
  it('末页修改每页数量后回到第一页，保留已应用的查询条件', async () => {
    Object.assign(state.filePage, { page: 8, keyword: '报告', status: 1, sort: 'name_asc' })
    api.listFiles.mockResolvedValueOnce({ ...page('new'), size: 50, total: 75 })
    await updateFileQuery({ size: 50 })
    expect(api.listFiles).toHaveBeenCalledWith(
      expect.objectContaining({
        page: 1,
        size: 50,
        keyword: '报告',
        status: 1,
        sort: 'name_asc',
      }),
    )
    expect(state.filePage.size).toBe(50)
    expect(state.filePage.page).toBe(1)
  })

  it('改变每页数量时，先前查询的迟到响应不能恢复旧数量', async () => {
    const previous = deferred()
    api.listFiles
      .mockReturnValueOnce(previous.promise)
      .mockResolvedValueOnce({ ...page('new'), size: 20 })
    const pending = refreshFiles()
    await updateFileQuery({ size: 20 })
    previous.resolve(page('old'))
    await pending
    expect(state.filePage.size).toBe(20)
    expect(state.files[0].fileName).toBe('new')
  })

  it.each([0, 101, 1.5, 'bad'])('忽略非法每页数量 %s', async (size) => {
    api.listFiles.mockResolvedValueOnce(page('default'))
    await updateFileQuery({ size })
    expect(api.listFiles).toHaveBeenCalledWith(expect.objectContaining({ size: 10 }))
  })

  it('旧搜索迟到时不覆盖新搜索结果，并取消旧请求', async () => {
    const old = deferred()
    api.listFiles.mockReturnValueOnce(old.promise).mockResolvedValueOnce(page('new'))
    const first = updateFileQuery({ keyword: 'old' })
    const signal = api.listFiles.mock.calls[0][0].signal
    await updateFileQuery({ keyword: 'new' })
    expect(signal.aborted).toBe(true)
    old.resolve(page('old'))
    await first
    expect(state.files[0].fileName).toBe('new')
    expect(state.filePage.keyword).toBe('new')
    expect(state.filesLoading).toBe(false)
  })

  it('旧请求报错不影响新请求的加载状态', async () => {
    const old = deferred(),
      latest = deferred()
    api.listFiles.mockReturnValueOnce(old.promise).mockReturnValueOnce(latest.promise)
    const first = refreshFiles(),
      second = refreshFiles()
    old.reject(new Error('旧请求失败'))
    await first
    expect(state.filesLoading).toBe(true)
    expect(state.filesError).toBe('')
    latest.resolve(page('new'))
    await second
    expect(state.filesLoading).toBe(false)
  })

  it('HTTP 错误显示可重试信息，成功后清除错误', async () => {
    api.listFiles
      .mockRejectedValueOnce(new api.ApiError(429, '请求过于频繁', 429))
      .mockResolvedValueOnce(page('new'))
    await refreshFiles()
    expect(state.filesError).toBe('请求过于频繁')
    expect(state.online).toBe(true)
    await refreshFiles()
    expect(state.filesError).toBe('')
  })

  it('删除末页后退回有效页', async () => {
    state.filePage.page = 3
    api.listFiles
      .mockResolvedValueOnce(page('empty', 3, 11))
      .mockResolvedValueOnce(page('last', 2, 11))
    await refreshFiles()
    expect(api.listFiles.mock.calls[1][0].page).toBe(2)
    expect(state.filePage.page).toBe(2)
    expect(state.filesLoading).toBe(false)
  })

  it('退出后的旧列表和统计响应不能恢复前一账号的数据', async () => {
    const files = deferred(),
      stats = deferred()
    api.listFiles.mockReturnValueOnce(files.promise)
    api.getStats.mockReturnValueOnce(stats.promise)
    const pending = Promise.all([refreshFiles(), refreshStats()])
    resetWorkspace()
    files.resolve(page('private'))
    stats.resolve({ doneFiles: 123 })
    await pending
    expect(state.files).toEqual([])
    expect(state.stats.doneFiles).toBe(0)
  })
})

describe('下载请求', () => {
  it('阻止重复点击，交给浏览器后展示真实状态而非下载完成', async () => {
    const ticket = deferred()
    api.createDownloadTicket.mockReturnValueOnce(ticket.promise)
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    const pending = downloadFile(file)
    expect(state.downloads[0].status).toBe('preparing')
    await downloadFile(file)
    expect(api.createDownloadTicket).toHaveBeenCalledOnce()
    ticket.resolve({ url: '/api/file/file-1/download?ticket=test' })
    await pending
    expect(click).toHaveBeenCalledOnce()
    expect(state.downloads[0].status).toBe('submitted')
    expect(state.toasts[0].text).toContain('已发起')
    expect(JSON.stringify(state.downloads)).not.toContain('ticket=')
  })

  it('票据失败保留错误，可重新申请票据', async () => {
    api.createDownloadTicket
      .mockRejectedValueOnce(new Error('服务暂不可用'))
      .mockResolvedValueOnce({ url: '/download' })
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    await downloadFile(file)
    expect(state.downloads[0].status).toBe('error')
    expect(state.downloads[0].error).toBe('服务暂不可用')
    await downloadFile(file)
    expect(state.downloads[0].status).toBe('submitted')
    expect(api.createDownloadTicket).toHaveBeenCalledTimes(2)
  })

  it('退出后收到票据不会启动下载或重建记录', async () => {
    const ticket = deferred()
    api.createDownloadTicket.mockReturnValueOnce(ticket.promise)
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    const pending = downloadFile(file)
    resetWorkspace()
    ticket.resolve({ url: '/download' })
    await pending
    expect(click).not.toHaveBeenCalled()
    expect(state.downloads).toEqual([])
  })

  it('未完成文件不可下载，清除记录保留正在准备的请求', async () => {
    await downloadFile({ ...file, status: 0 })
    expect(api.createDownloadTicket).not.toHaveBeenCalled()
    state.downloads = [{ status: 'submitted' }, { status: 'preparing' }, { status: 'error' }]
    clearDownloadHistory()
    expect(state.downloads).toEqual([{ status: 'preparing' }])
  })
})

describe('上传后自动入库绑定', () => {
  it('指定 targetKbId 秒传完成后自动调用 bindKbFiles 并触发 onBound 回调', async () => {
    vi.useRealTimers()
    vi.stubGlobal('Worker', undefined)
    vi.stubGlobal('crypto', undefined)
    setSession({ token: 'tok-kb', user: { id: 1, username: 'alice', role: 'USER' } })
    resetWorkspace()
    setStorageUser(1)

    api.listFiles.mockResolvedValue({ items: [], page: 1, size: 10, total: 0 })
    api.getStats.mockResolvedValue({})
    api.initUpload.mockResolvedValue({
      fileId: 'f-instant-1',
      chunkTotal: 0,
      chunkSize: 5,
      uploadedIndexes: [],
      instant: true,
    })
    api.bindKbFiles.mockResolvedValue({ bound: 1, skipped: 0 })
    const onBound = vi.fn()

    addFiles([new File(['# policy'], 'policy.md', { lastModified: 1 })], {
      targetKbId: 'kb-team-1',
      targetKbName: '研发规范库',
      onBound,
    })
    await flushPromises()
    await new Promise((r) => setTimeout(r, 20))
    await flushPromises()

    expect(api.bindKbFiles).toHaveBeenCalledWith(
      'kb-team-1',
      { fileIds: ['f-instant-1'] },
      { signal: expect.any(AbortSignal) },
    )
    expect(onBound).toHaveBeenCalledWith('kb-team-1', 'f-instant-1', { bound: 1, skipped: 0 })
    expect(state.tasks[0].state).toBe('instant')
    expect(state.toasts.some((t) => t.text.includes('研发规范库') && t.type === 'success')).toBe(
      true,
    )
    vi.unstubAllGlobals()
  })

  it('bindKbFiles 失败时把任务标记为上传失败并弹出错误提示，不弹出成功提示且不残留断点记录', async () => {
    vi.useRealTimers()
    vi.stubGlobal('Worker', undefined)
    vi.stubGlobal('crypto', undefined)
    setSession({ token: 'tok-kb-err', user: { id: 1, username: 'alice', role: 'USER' } })
    resetWorkspace()
    setStorageUser(1)

    api.listFiles.mockResolvedValue({ items: [], page: 1, size: 10, total: 0 })
    api.getStats.mockResolvedValue({})
    api.initUpload.mockResolvedValue({
      fileId: 'f-instant-2',
      chunkTotal: 0,
      chunkSize: 5,
      uploadedIndexes: [],
      instant: true,
    })
    api.bindKbFiles.mockRejectedValue(new Error('无写入权限'))

    addFiles([new File(['# note'], 'note.md', { lastModified: 2 })], {
      targetKbId: 'kb-team-2',
      targetKbName: '只读团队库',
    })
    await flushPromises()
    await new Promise((r) => setTimeout(r, 20))
    await flushPromises()

    expect(state.tasks[0].state).toBe('error')
    expect(state.tasks[0].message).toContain('文件已上传，但加入知识库')
    expect(state.pendingResumable).toEqual([])
    expect(state.toasts.some((t) => t.type === 'error' && t.text.includes('上传失败'))).toBe(true)
    expect(state.toasts.some((t) => t.type === 'success')).toBe(false)
    vi.unstubAllGlobals()
  })

  it('不支持的格式、空文件或超限文件直接拒传并标为失败，不调用上传与绑定接口且不写断点记录', async () => {
    vi.useRealTimers()
    vi.stubGlobal('Worker', undefined)
    vi.stubGlobal('crypto', undefined)
    setSession({ token: 'tok-kb-invalid', user: { id: 1, username: 'alice', role: 'USER' } })
    resetWorkspace()
    setStorageUser(1)
    state.config.ragMaxIndexFileBytes = 1024

    addFiles(
      [
        new File(['bin'], 'video.mp4', { lastModified: 1 }),
        new File([], 'empty.md', { lastModified: 2 }),
        { name: 'big.pdf', size: 2048, lastModified: 3 },
      ],
      {
        targetKbId: 'kb-team-1',
        targetKbName: '研发规范库',
      },
    )
    await flushPromises()
    await new Promise((r) => setTimeout(r, 20))
    await flushPromises()

    expect(api.initUpload).not.toHaveBeenCalled()
    expect(api.bindKbFiles).not.toHaveBeenCalled()
    expect(state.tasks.map((t) => t.state)).toEqual(['error', 'error', 'error'])
    expect(state.tasks[0].message).toContain('暂不支持解析该文件格式')
    expect(state.tasks[1].message).toContain('空文件不参与知识库索引')
    expect(state.tasks[2].message).toContain('超过知识库索引上限')
    expect(state.pendingResumable).toEqual([])
    vi.unstubAllGlobals()
  })

  it('后端返回 skipped 且 bound 为 0 时标记为上传失败', async () => {
    vi.useRealTimers()
    vi.stubGlobal('Worker', undefined)
    vi.stubGlobal('crypto', undefined)
    setSession({ token: 'tok-kb-skip', user: { id: 1, username: 'alice', role: 'USER' } })
    resetWorkspace()
    setStorageUser(1)

    api.listFiles.mockResolvedValue({ items: [], page: 1, size: 10, total: 0 })
    api.getStats.mockResolvedValue({})
    api.initUpload.mockResolvedValue({
      fileId: 'f-instant-3',
      chunkTotal: 0,
      chunkSize: 5,
      uploadedIndexes: [],
      instant: true,
    })
    api.bindKbFiles.mockResolvedValue({ bound: 0, skipped: 1 })

    addFiles([new File(['# doc'], 'doc.md', { lastModified: 4 })], {
      targetKbId: 'kb-team-1',
      targetKbName: '研发规范库',
    })
    await flushPromises()
    await new Promise((r) => setTimeout(r, 20))
    await flushPromises()

    expect(state.tasks[0].state).toBe('error')
    expect(state.tasks[0].message).toContain('不支持知识库索引')
    expect(state.toasts.some((t) => t.type === 'error' && t.text.includes('上传失败'))).toBe(true)
    expect(state.toasts.some((t) => t.type === 'success')).toBe(false)
    vi.unstubAllGlobals()
  })

  it('秒传或分片上传成功后绑定知识库失败，重试时保留首次 fileId 只补做绑定而不重新 initUpload', async () => {
    vi.useRealTimers()
    vi.stubGlobal('Worker', undefined)
    vi.stubGlobal('crypto', undefined)
    setSession({ token: 'tok-kb-retry', user: { id: 1, username: 'alice', role: 'USER' } })
    resetWorkspace()
    setStorageUser(1)

    api.listFiles.mockResolvedValue({ items: [], page: 1, size: 10, total: 0 })
    api.getStats.mockResolvedValue({})

    // 1) 秒传命中但首次绑定失败 -> resumeTask 仅补做绑定
    api.initUpload.mockResolvedValueOnce({
      fileId: 'f-instant-keep',
      chunkTotal: 0,
      chunkSize: 5,
      uploadedIndexes: [],
      instant: true,
    })
    api.bindKbFiles
      .mockRejectedValueOnce(new Error('服务繁忙'))
      .mockResolvedValueOnce({ bound: 1, skipped: 0 })

    addFiles([new File(['# retry-instant'], 'retry-instant.md', { lastModified: 5 })], {
      targetKbId: 'kb-team-retry',
      targetKbName: '协作库',
    })
    await flushPromises()
    await new Promise((r) => setTimeout(r, 20))
    await flushPromises()

    expect(state.tasks[0].state).toBe('error')
    expect(state.tasks[0].fileId).toBe('f-instant-keep')
    expect(api.initUpload).toHaveBeenCalledTimes(1)
    expect(api.bindKbFiles).toHaveBeenCalledTimes(1)

    resumeTask(state.tasks[0])
    await flushPromises()
    await new Promise((r) => setTimeout(r, 20))
    await flushPromises()

    expect(api.initUpload).toHaveBeenCalledTimes(1)
    expect(api.bindKbFiles).toHaveBeenCalledTimes(2)
    expect(api.bindKbFiles).toHaveBeenLastCalledWith(
      'kb-team-retry',
      { fileIds: ['f-instant-keep'] },
      { signal: expect.any(AbortSignal) },
    )
    expect(state.tasks[0].state).toBe('instant')

    // 2) 分片上传完成但首次绑定失败 -> resumeTask 不重新 init/uploadChunk/complete，只补做绑定
    resetWorkspace()
    api.initUpload.mockClear()
    api.uploadChunk.mockClear()
    api.completeUpload.mockClear()
    api.bindKbFiles.mockClear()

    api.initUpload.mockResolvedValueOnce({
      fileId: 'f-chunk-keep',
      chunkTotal: 1,
      chunkSize: 1024,
      uploadedIndexes: [],
      instant: false,
    })
    api.uploadChunk.mockResolvedValueOnce({})
    api.completeUpload.mockResolvedValueOnce({ fileId: 'f-chunk-keep', fileName: 'retry-chunk.md' })
    api.bindKbFiles
      .mockRejectedValueOnce(new Error('绑定超时'))
      .mockResolvedValueOnce({ bound: 1, skipped: 0 })

    addFiles([new File(['# retry-chunk'], 'retry-chunk.md', { lastModified: 6 })], {
      targetKbId: 'kb-team-retry',
      targetKbName: '协作库',
    })
    await flushPromises()
    await new Promise((r) => setTimeout(r, 20))
    await flushPromises()

    expect(state.tasks[0].state).toBe('error')
    expect(api.initUpload).toHaveBeenCalledTimes(1)
    expect(api.uploadChunk).toHaveBeenCalledTimes(1)
    expect(api.completeUpload).toHaveBeenCalledTimes(1)

    resumeTask(state.tasks[0])
    await flushPromises()
    await new Promise((r) => setTimeout(r, 20))
    await flushPromises()

    expect(api.initUpload).toHaveBeenCalledTimes(1)
    expect(api.uploadChunk).toHaveBeenCalledTimes(1)
    expect(api.completeUpload).toHaveBeenCalledTimes(1)
    expect(api.bindKbFiles).toHaveBeenCalledTimes(2)
    expect(api.bindKbFiles).toHaveBeenLastCalledWith(
      'kb-team-retry',
      { fileIds: ['f-chunk-keep'] },
      { signal: expect.any(AbortSignal) },
    )
    expect(state.tasks[0].state).toBe('done')
    vi.unstubAllGlobals()
  })
})
