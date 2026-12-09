import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('../lib/api', () => ({
  createDownloadTicket: vi.fn(),
  createFileText: vi.fn(),
  createKbFileText: vi.fn(),
  createKbPreviewTicket: vi.fn(),
  fetchTextPreview: vi.fn(),
  saveFileText: vi.fn(),
  saveKbFileText: vi.fn(),
}))

vi.mock('../stores/uploader', () => ({
  toast: vi.fn(),
}))

import {
  createDownloadTicket,
  createFileText,
  createKbFileText,
  createKbPreviewTicket,
  fetchTextPreview,
  saveFileText,
  saveKbFileText,
} from '../lib/api'
import { clearSession, setSession } from '../lib/auth'
import FileTextEditorDialog from './FileTextEditorDialog.vue'

describe('FileTextEditorDialog', () => {
  const baseProps = {
    kbId: 'kb-1',
    file: { fileId: 'f-1', fileName: 'notes.md' },
  }

  beforeEach(() => {
    vi.clearAllMocks()
    clearSession({ notify: false })
    createDownloadTicket.mockResolvedValue({ url: '/api/file/f-1/download?ticket=tk' })
    createFileText.mockResolvedValue({ fileId: 'f-new', fileName: 'draft.md' })
    createKbFileText.mockResolvedValue({ fileId: 'f-kb-new', fileName: 'wiki.md' })
    createKbPreviewTicket.mockResolvedValue({ url: '/api/kb/kb-1/files/f-1/preview?ticket=tk' })
    fetchTextPreview.mockResolvedValue({ text: 'hello world', truncated: false, totalSize: 11 })
    saveFileText.mockResolvedValue({ fileId: 'f-1' })
    saveKbFileText.mockResolvedValue({})
  })

  afterEach(() => {
    clearSession({ notify: false })
    vi.restoreAllMocks()
  })

  it('预览票据请求失败后禁用保存且不展示编辑框', async () => {
    createKbPreviewTicket.mockRejectedValue(new Error('票据签发失败'))

    const wrapper = mount(FileTextEditorDialog, { props: baseProps })
    await flushPromises()

    expect(wrapper.find('[role="alert"]').text()).toContain('票据签发失败')
    expect(wrapper.find('[data-testid="kb-text-editor-input"]').exists()).toBe(false)
    const saveBtn = wrapper.find('[data-testid="kb-text-editor-save"]')
    expect(saveBtn.attributes('disabled')).toBeDefined()

    await saveBtn.trigger('click')
    expect(saveKbFileText).not.toHaveBeenCalled()
  })

  it('正文请求失败后禁用保存且不会用空串覆盖原文件', async () => {
    fetchTextPreview.mockRejectedValue(new Error('网络超时'))

    const wrapper = mount(FileTextEditorDialog, { props: baseProps })
    await flushPromises()

    expect(wrapper.find('[role="alert"]').text()).toContain('网络超时')
    expect(wrapper.find('[data-testid="kb-text-editor-input"]').exists()).toBe(false)
    const saveBtn = wrapper.find('[data-testid="kb-text-editor-save"]')
    expect(saveBtn.attributes('disabled')).toBeDefined()

    await saveBtn.trigger('click')
    expect(saveKbFileText).not.toHaveBeenCalled()
  })

  it('文件被截断超过 5MB 时展示警告并禁用保存', async () => {
    fetchTextPreview.mockResolvedValue({ text: 'partial', truncated: true, totalSize: 6_000_000 })

    const wrapper = mount(FileTextEditorDialog, { props: baseProps })
    await flushPromises()

    expect(wrapper.find('.warn-tip').exists()).toBe(true)
    const saveBtn = wrapper.find('[data-testid="kb-text-editor-save"]')
    expect(saveBtn.attributes('disabled')).toBeDefined()
    expect(saveKbFileText).not.toHaveBeenCalled()
  })

  it('完整载入后允许用户主动清空文档并保存空串', async () => {
    const wrapper = mount(FileTextEditorDialog, { props: baseProps })
    await flushPromises()

    const textarea = wrapper.find('[data-testid="kb-text-editor-input"]')
    expect(textarea.exists()).toBe(true)
    expect(textarea.element.value).toBe('hello world')

    await textarea.setValue('')
    const saveBtn = wrapper.find('[data-testid="kb-text-editor-save"]')
    expect(saveBtn.attributes('disabled')).toBeUndefined()

    await saveBtn.trigger('click')
    await flushPromises()

    expect(saveKbFileText).toHaveBeenCalledWith('kb-1', 'f-1', '')
    expect(wrapper.emitted('saved')).toBeTruthy()
    expect(wrapper.emitted('close')).toBeTruthy()
  })

  it('真实 fetchTextPreview 遇到 HTTP 500 或 HTTP 200 业务错误 JSON 时均拒绝保存', async () => {
    const actualApi = await vi.importActual('../lib/api')
    fetchTextPreview.mockImplementation(actualApi.fetchTextPreview)

    const errorPayload = JSON.stringify({
      code: 20006,
      msg: '存储中的文件缺失或大小不符，无法下载',
      data: null,
    })

    for (const status of [500, 200]) {
      const fetchStub = vi.fn().mockResolvedValue({
        ok: status >= 200 && status < 300,
        status,
        headers: new Headers({ 'Content-Type': 'application/json' }),
        text: () => Promise.resolve(errorPayload),
        arrayBuffer: async () => new TextEncoder().encode(errorPayload).buffer,
      })
      vi.stubGlobal('fetch', fetchStub)
      try {
        const wrapper = mount(FileTextEditorDialog, { props: baseProps })
        await flushPromises()

        expect(wrapper.find('[role="alert"]').text()).toContain(
          '存储中的文件缺失或大小不符，无法下载',
        )
        expect(wrapper.find('[data-testid="kb-text-editor-input"]').exists()).toBe(false)
        const saveBtn = wrapper.find('[data-testid="kb-text-editor-save"]')
        expect(saveBtn.attributes('disabled')).toBeDefined()

        await saveBtn.trigger('click')
        expect(saveKbFileText).not.toHaveBeenCalled()
      } finally {
        vi.unstubAllGlobals()
      }
    }
  })

  it('阻止保存非 UTF-8 原文，保留合法 UTF-8 文件的 BOM', async () => {
    const actualApi = await vi.importActual('../lib/api')
    fetchTextPreview.mockImplementation(actualApi.fetchTextPreview)
    const fetchStub = vi.fn()
    vi.stubGlobal('fetch', fetchStub)
    try {
      fetchStub.mockResolvedValueOnce(new Response(Uint8Array.of(0xd6, 0xd0, 0xce, 0xc4)))
      const invalid = mount(FileTextEditorDialog, { props: baseProps })
      await flushPromises()
      expect(invalid.get('[role="alert"]').text()).toContain('UTF-8')
      expect(invalid.get('[data-testid="kb-text-editor-save"]').element.disabled).toBe(true)
      expect(saveKbFileText).not.toHaveBeenCalled()
      invalid.unmount()

      fetchStub.mockResolvedValueOnce(new Response(new TextEncoder().encode('\uFEFF中文')))
      const valid = mount(FileTextEditorDialog, { props: baseProps })
      await flushPromises()
      await valid.get('[data-testid="kb-text-editor-save"]').trigger('click')
      expect(saveKbFileText).toHaveBeenCalledWith('kb-1', 'f-1', '\uFEFF中文')
      valid.unmount()
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('登录态优先使用 Bearer Token 拉取正文，不签发票据且不拼接 ticket 参数', async () => {
    setSession({ token: 'tok-edit', user: { id: 1, username: 'alice', role: 'USER' } })

    const wrapper = mount(FileTextEditorDialog, {
      props: {
        kbId: 'kb-1',
        file: { fileId: 'f-1', fileName: 'notes.md', fileSize: 0, fileHash: 'h-123' },
      },
    })
    await flushPromises()

    expect(createKbPreviewTicket).not.toHaveBeenCalled()
    expect(fetchTextPreview).toHaveBeenCalledWith(
      '/api/kb/kb-1/files/f-1/content?inline=true',
      5 * 1024 * 1024,
      expect.objectContaining({ auth: true, fileSize: 0, signal: expect.any(AbortSignal) }),
    )
    wrapper.unmount()
  })

  it('保存时携带 fileHash 作为 expectedFileHash，超过 maxBytes 限制时在前端拦截', async () => {
    const wrapper = mount(FileTextEditorDialog, {
      props: {
        kbId: 'kb-1',
        file: { fileId: 'f-1', fileName: 'notes.md', fileHash: 'hash-v1' },
        maxBytes: 10,
      },
    })
    await flushPromises()

    const textarea = wrapper.get('[data-testid="kb-text-editor-input"]')
    await textarea.setValue('12345678901')
    await wrapper.get('[data-testid="kb-text-editor-save"]').trigger('click')
    await flushPromises()

    expect(saveKbFileText).not.toHaveBeenCalled()
    expect(wrapper.find('[role="alert"]').text()).toContain('超过在线编辑上限')

    await textarea.setValue('ok')
    await wrapper.get('[data-testid="kb-text-editor-save"]').trigger('click')
    await flushPromises()

    expect(saveKbFileText).toHaveBeenCalledWith('kb-1', 'f-1', 'ok', 'hash-v1')
    wrapper.unmount()
  })

  it('存在未保存修改时关闭弹窗需二次确认，Esc 无需聚焦即可关闭，保存中忽略关闭', async () => {
    const confirmSpy = vi.spyOn(window, 'confirm').mockReturnValue(false)
    const wrapper = mount(FileTextEditorDialog, { props: baseProps })
    await flushPromises()

    // 未修改直接按 Esc 关闭
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    expect(confirmSpy).not.toHaveBeenCalled()
    expect(wrapper.emitted('close')).toHaveLength(1)

    // 修改后按 Esc 或点取消触发确认
    await wrapper.get('[data-testid="kb-text-editor-input"]').setValue('edited')
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    expect(confirmSpy).toHaveBeenCalledTimes(1)
    expect(wrapper.emitted('close')).toHaveLength(1)

    confirmSpy.mockReturnValue(true)
    await wrapper.find('.panel-backdrop').trigger('click')
    expect(wrapper.emitted('close')).toHaveLength(2)
    wrapper.unmount()
  })

  it('优先使用加载响应中的 ETag 作为 expectedFileHash，遇到 43013 冲突时保留用户草稿并提供重载按钮', async () => {
    fetchTextPreview.mockResolvedValue({
      text: 'server v2',
      truncated: false,
      totalSize: 9,
      etag: 'etag-v2',
    })
    const conflictErr = Object.assign(new Error('文件已被他人修改，请刷新后重新编辑'), {
      code: 43013,
    })
    saveKbFileText.mockRejectedValueOnce(conflictErr)

    const wrapper = mount(FileTextEditorDialog, {
      props: {
        kbId: 'kb-1',
        file: { fileId: 'f-1', fileName: 'notes.md', fileHash: 'stale-list-hash' },
      },
    })
    await flushPromises()

    const textarea = wrapper.get('[data-testid="kb-text-editor-input"]')
    await textarea.setValue('my unsaved draft')
    await wrapper.get('[data-testid="kb-text-editor-save"]').trigger('click')
    await flushPromises()

    expect(saveKbFileText).toHaveBeenCalledWith('kb-1', 'f-1', 'my unsaved draft', 'etag-v2')
    expect(wrapper.emitted('close')).toBeUndefined()
    expect(textarea.element.value).toBe('my unsaved draft')
    expect(wrapper.get('[role="alert"]').text()).toContain('文件已被他人修改')
    expect(wrapper.find('[data-testid="kb-text-editor-reload"]').exists()).toBe(true)

    const confirmSpy = vi.spyOn(window, 'confirm').mockReturnValue(true)
    fetchTextPreview.mockResolvedValueOnce({
      text: 'server v3',
      truncated: false,
      totalSize: 9,
      etag: 'etag-v3',
    })
    await wrapper.get('[data-testid="kb-text-editor-reload"]').trigger('click')
    await flushPromises()

    expect(confirmSpy).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-testid="kb-text-editor-input"]').element.value).toBe('server v3')
    confirmSpy.mockRestore()
    wrapper.unmount()
  })

  it('文件库编辑模式支持加载与原地保存，并支持 Ctrl+S 快捷保存', async () => {
    setSession({ token: 'tok-file', user: { id: 1, username: 'alice', role: 'USER' } })
    fetchTextPreview.mockResolvedValue({
      text: '# 原文档',
      truncated: false,
      totalSize: 11,
      etag: 'file-etag-1',
    })

    const wrapper = mount(FileTextEditorDialog, {
      props: {
        mode: 'edit',
        file: { fileId: 'f-9', fileName: 'readme.md', fileSize: 11 },
      },
    })
    await flushPromises()

    expect(fetchTextPreview).toHaveBeenCalledWith(
      '/api/file/f-9/download?inline=true',
      5 * 1024 * 1024,
      expect.objectContaining({ auth: true, forEditing: true }),
    )
    expect(wrapper.find('[data-testid="editor-markdown-preview"] h1').text()).toBe('原文档')

    await wrapper.get('[data-testid="kb-text-editor-input"]').setValue('# 新标题\n\n正文')
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 's', ctrlKey: true }))
    await flushPromises()

    expect(saveFileText).toHaveBeenCalledWith('f-9', '# 新标题\n\n正文', 'file-etag-1')
    expect(wrapper.emitted('saved')).toBeTruthy()
    expect(wrapper.emitted('close')).toBeTruthy()
    wrapper.unmount()
  })

  it('文件库新建模式自动补齐后缀、处理同名冲突覆盖与实时 Markdown 预览', async () => {
    const dupErr = Object.assign(new Error('当前目录已存在同名文件：周报.md'), { code: 10009 })
    createFileText.mockRejectedValueOnce(dupErr)

    const wrapper = mount(FileTextEditorDialog, {
      props: {
        mode: 'create',
        initialDir: 'docs/2026',
      },
    })
    await flushPromises()

    await wrapper.get('[data-testid="text-editor-filename"]').setValue('周报')
    await wrapper
      .get('[data-testid="kb-text-editor-input"]')
      .setValue('# 第12周\n\n<script>alert(1)</script>')
    expect(wrapper.find('[data-testid="editor-markdown-preview"] h1').text()).toBe('第12周')
    expect(wrapper.find('[data-testid="editor-markdown-preview"] script').exists()).toBe(false)

    await wrapper.get('[data-testid="kb-text-editor-save"]').trigger('click')
    await flushPromises()

    expect(createFileText).toHaveBeenCalledWith({
      fileName: '周报.md',
      dir: 'docs/2026',
      content: '# 第12周\n\n<script>alert(1)</script>',
      overwrite: false,
    })
    expect(wrapper.find('[data-testid="text-editor-overwrite"]').exists()).toBe(true)

    await wrapper.get('[data-testid="text-editor-overwrite"]').trigger('click')
    await flushPromises()

    expect(createFileText).toHaveBeenLastCalledWith({
      fileName: '周报.md',
      dir: 'docs/2026',
      content: '# 第12周\n\n<script>alert(1)</script>',
      overwrite: true,
    })
    expect(wrapper.emitted('saved')).toBeTruthy()
    wrapper.unmount()
  })

  it('知识库新建模式拦截空内容，填写后调用 createKbFileText 保存并入库', async () => {
    const wrapper = mount(FileTextEditorDialog, {
      props: {
        mode: 'create',
        kbId: 'kb-9',
        kbName: '研发手册',
      },
    })
    await flushPromises()

    await wrapper.get('[data-testid="text-editor-filename"]').setValue('deploy')
    await wrapper.get('[data-testid="ext-chip-txt"]').trigger('click')
    await wrapper.get('[data-testid="kb-text-editor-save"]').trigger('click')
    await flushPromises()

    expect(createKbFileText).not.toHaveBeenCalled()
    expect(wrapper.get('[role="alert"]').text()).toContain('空文档不参与知识库索引')

    await wrapper.get('[data-testid="kb-text-editor-input"]').setValue('部署步骤一')
    await wrapper.get('[data-testid="kb-text-editor-save"]').trigger('click')
    await flushPromises()

    expect(createKbFileText).toHaveBeenCalledWith('kb-9', {
      fileName: 'deploy.txt',
      dir: '',
      content: '部署步骤一',
      overwrite: false,
    })
    expect(wrapper.emitted('saved')).toBeTruthy()
    wrapper.unmount()
  })
})
