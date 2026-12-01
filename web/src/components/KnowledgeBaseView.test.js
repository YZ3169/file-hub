import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import KnowledgeBaseView from './KnowledgeBaseView.vue'
import { setSession } from '../lib/auth'
import { state as uploaderState } from '../stores/uploader'

const apiMocks = vi.hoisted(() => ({
  getRagHealth: vi.fn(),
  listKbs: vi.fn(),
  listKbFiles: vi.fn(),
  listKbMembers: vi.fn(),
  listPendingEditGrants: vi.fn(),
  listRagSessions: vi.fn(),
  listRagMessages: vi.fn(),
  createKbPreviewTicket: vi.fn(),
  streamRagChat: vi.fn(),
  searchRag: vi.fn(),
  decideEditGrant: vi.fn(),
  createKb: vi.fn(),
  updateKb: vi.fn(),
  deleteKb: vi.fn(),
  upsertKbMember: vi.fn(),
  removeKbMember: vi.fn(),
  reindexKb: vi.fn(),
  unbindKbFile: vi.fn(),
  requestKbEdit: vi.fn(),
  grantKbEdit: vi.fn(),
  listKbFileGrants: vi.fn(),
  revokeEditGrant: vi.fn(),
  uploadKbFileContent: vi.fn(),
  createRagSession: vi.fn(),
  deleteRagSession: vi.fn(),
  fetchTextPreview: vi.fn(),
}))

const uploaderMocks = vi.hoisted(() => ({
  addFiles: vi.fn(),
  toast: vi.fn(),
}))

vi.mock('../lib/api', () => apiMocks)
vi.mock('../stores/uploader', async (importOriginal) => {
  const actual = await importOriginal()
  return {
    ...actual,
    addFiles: uploaderMocks.addFiles,
    toast: uploaderMocks.toast,
  }
})

describe('KnowledgeBaseView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    uploaderState.tasks = []
    setSession({ token: 'tok-1', user: { id: 1, username: 'alice', role: 'USER' } })
    apiMocks.listKbs.mockResolvedValue([
      {
        kbId: 'kb-personal',
        name: '个人知识库',
        description: '',
        spaceType: 'PERSONAL',
        ownerId: 1,
        ownerUsername: 'alice',
        myRole: 'ADMIN',
        autoFolders: [],
        fileCount: 1,
        searchableCount: 1,
      },
    ])
    apiMocks.listKbFiles.mockResolvedValue([
      {
        kbId: 'kb-personal',
        fileId: 'f-1',
        fileHash: 'a'.repeat(64),
        fileName: 'guide.md',
        relativePath: 'docs/guide.md',
        ownerId: 1,
        ownerUsername: 'alice',
        bindSource: 'MANUAL',
        indexStatus: 'READY',
        chunkCount: 3,
        errorMessage: null,
        canEdit: true,
        textEditable: true,
        hasPendingEditRequest: false,
      },
    ])
    apiMocks.listPendingEditGrants.mockResolvedValue([])
    apiMocks.listRagSessions.mockResolvedValue([])
    apiMocks.listRagMessages.mockResolvedValue([])
    apiMocks.createKbPreviewTicket.mockResolvedValue({
      ticket: 't-1',
      url: '/api/kb/kb-personal/files/f-1/content?ticket=t-1',
    })
    apiMocks.fetchTextPreview.mockResolvedValue({
      text: '# 原文内容',
      truncated: false,
      totalSize: 12,
    })
  })

  it('rag-service 离线时展示温和降级提示', async () => {
    apiMocks.getRagHealth.mockResolvedValue({
      enabled: true,
      online: false,
      message: 'RAG 服务未连接（仅影响知识库检索与问答）',
    })

    const wrapper = mount(KnowledgeBaseView)
    await flushPromises()

    expect(wrapper.find('[data-testid="rag-offline-banner"]').text()).toContain('RAG 服务未连接')
  })

  it('流式问答展示回答与可点击预览的原文引用', async () => {
    apiMocks.getRagHealth.mockResolvedValue({
      enabled: true,
      online: true,
      qdrantMode: 'local',
      embeddingModel: 'bge-m3',
      chatModel: 'gpt-4o-mini',
      embeddingConfigured: true,
      chatConfigured: true,
      message: 'ok',
    })
    apiMocks.streamRagChat.mockImplementation(async (_req, { onEvent }) => {
      onEvent('session', { sessionId: 'sess-1' })
      onEvent('citations', [
        {
          index: 1,
          kbId: 'kb-personal',
          fileId: 'f-1',
          fileName: 'guide.md',
          relativePath: 'docs/guide.md',
          pageNo: null,
          heading: '部署',
          snippet: '支持离线模式',
          score: 0.9,
          retrievalMode: 'HYBRID',
        },
      ])
      onEvent('delta', { content: '支持离线知识库 [1]。' })
      onEvent('done', { retrievalMode: 'HYBRID' })
    })

    const wrapper = mount(KnowledgeBaseView)
    await flushPromises()

    expect(wrapper.find('[data-testid="rag-strict-badge"]').exists()).toBe(true)
    expect(wrapper.find('.strict-toggle input[type="checkbox"]').exists()).toBe(false)

    await wrapper.find('[data-testid="rag-chat-input"]').setValue('支持离线吗？')
    await wrapper.find('form.chat-composer').trigger('submit')
    await flushPromises()

    expect(apiMocks.streamRagChat).toHaveBeenCalledWith(
      expect.objectContaining({ strictMode: true }),
      expect.any(Object),
    )
    expect(wrapper.find('[data-testid="rag-chat-messages"]').text()).toContain(
      '支持离线知识库 [1]。',
    )
    const citationBtn = wrapper.find('[data-testid="citation-pill"]')
    expect(citationBtn.exists()).toBe(true)

    await citationBtn.trigger('click')
    await flushPromises()

    expect(apiMocks.createKbPreviewTicket).toHaveBeenCalledWith('kb-personal', 'f-1')
    expect(wrapper.find('[data-testid="file-preview-dialog"]').exists()).toBe(true)
  })

  it('PDF 引用点击时自动拼接 #page=N 跳页参数', async () => {
    apiMocks.getRagHealth.mockResolvedValue({
      enabled: true,
      online: true,
      qdrantMode: 'local',
      embeddingModel: 'bge-m3',
      chatModel: 'gpt-4o-mini',
      embeddingConfigured: true,
      chatConfigured: true,
      message: 'ok',
    })
    apiMocks.createKbPreviewTicket.mockResolvedValue({
      ticket: 't-pdf',
      url: '/api/kb/kb-personal/files/f-pdf/content?ticket=t-pdf',
    })
    apiMocks.streamRagChat.mockImplementation(async (_req, { onEvent }) => {
      onEvent('session', { sessionId: 'sess-pdf' })
      onEvent('citations', [
        {
          index: 1,
          kbId: 'kb-personal',
          fileId: 'f-pdf',
          fileName: 'manual.pdf',
          relativePath: 'docs/manual.pdf',
          pageNo: 3,
          heading: '',
          snippet: '第3页规范',
          score: 0.92,
          retrievalMode: 'HYBRID',
        },
      ])
      onEvent('delta', { content: '见第3页 [1]。' })
      onEvent('done', { retrievalMode: 'HYBRID' })
    })

    const wrapper = mount(KnowledgeBaseView)
    await flushPromises()

    await wrapper.find('[data-testid="rag-chat-input"]').setValue('第3页讲什么？')
    await wrapper.find('form.chat-composer').trigger('submit')
    await flushPromises()

    await wrapper.find('[data-testid="citation-pill"]').trigger('click')
    await flushPromises()

    const iframe = wrapper.find('[data-testid="file-preview-dialog"] iframe')
    expect(iframe.exists()).toBe(true)
    expect(iframe.attributes('src')).toContain('#page=3')
  })

  it('文档页签支持个人与团队可写知识库直接上传入库，只读成员不显示上传按钮', async () => {
    apiMocks.getRagHealth.mockResolvedValue({
      enabled: true,
      online: true,
      qdrantMode: 'local',
      embeddingModel: 'bge-m3',
      chatModel: 'gpt-4o-mini',
      embeddingConfigured: true,
      chatConfigured: true,
      message: 'ok',
    })
    apiMocks.listKbs.mockResolvedValue([
      {
        kbId: 'kb-personal',
        name: '个人知识库',
        description: '',
        spaceType: 'PERSONAL',
        ownerId: 1,
        ownerUsername: 'alice',
        myRole: 'ADMIN',
        autoFolders: [],
        fileCount: 1,
        searchableCount: 1,
      },
      {
        kbId: 'kb-team-editor',
        name: '研发团队库',
        description: '',
        spaceType: 'TEAM',
        ownerId: 2,
        ownerUsername: 'bob',
        myRole: 'EDITOR',
        autoFolders: [],
        fileCount: 0,
        searchableCount: 0,
      },
      {
        kbId: 'kb-team-viewer',
        name: '只读团队库',
        description: '',
        spaceType: 'TEAM',
        ownerId: 2,
        ownerUsername: 'bob',
        myRole: 'VIEWER',
        autoFolders: [],
        fileCount: 0,
        searchableCount: 0,
      },
    ])
    apiMocks.listKbMembers.mockResolvedValue([])

    const wrapper = mount(KnowledgeBaseView)
    await flushPromises()

    await wrapper.findAll('button.tab-btn')[2].trigger('click')
    await flushPromises()

    const uploadBtn = wrapper.find('[data-testid="kb-upload-doc-btn"]')
    expect(uploadBtn.exists()).toBe(true)
    expect(uploadBtn.text()).toContain('上传到个人知识库')

    // 切换到团队（EDITOR）知识库并选文件触发上传
    await wrapper.findAll('button.kb-item')[1].trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="kb-upload-doc-btn"]').text()).toContain('上传到团队知识库')

    const input = wrapper.get('[data-testid="kb-upload-doc-input"]')
    const file = new File(['# doc'], 'team-spec.md')
    Object.defineProperty(input.element, 'files', { value: [file] })
    await input.trigger('change')

    expect(uploaderMocks.addFiles).toHaveBeenCalledWith(
      [file],
      expect.objectContaining({
        targetKbId: 'kb-team-editor',
        targetKbName: '研发团队库',
        onBound: expect.any(Function),
      }),
    )

    // 切换到只读（VIEWER）团队知识库，不展示上传按钮
    await wrapper.findAll('button.kb-item')[2].trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="kb-upload-doc-btn"]').exists()).toBe(false)
  })

  it('文档页签展示当前知识库的上传任务进度与失败重试入口，并拦截空文件/超限覆盖上传', async () => {
    apiMocks.getRagHealth.mockResolvedValue({
      enabled: true,
      online: true,
      qdrantMode: 'local',
      embeddingModel: 'bge-m3',
      chatModel: 'gpt-4o-mini',
      embeddingConfigured: true,
      chatConfigured: true,
      message: 'ok',
    })
    uploaderState.tasks = [
      {
        id: 't-fail',
        name: 'bad.mp4',
        relativePath: '',
        size: 1024,
        completedBytes: 0,
        uploadedChunks: 0,
        chunkTotal: 1,
        chunkStates: ['pending'],
        hashProgress: 0,
        speed: 0,
        eta: 0,
        state: 'error',
        message: '暂不支持解析该文件格式，无法加入知识库',
        hash: '',
        targetKbId: 'kb-personal',
      },
    ]

    const wrapper = mount(KnowledgeBaseView)
    await flushPromises()
    await wrapper.findAll('button.tab-btn')[2].trigger('click')
    await flushPromises()

    const queue = wrapper.get('[data-testid="kb-upload-queue"]')
    expect(queue.text()).toContain('bad.mp4')
    expect(queue.text()).toContain('暂不支持解析该文件格式')
    expect(queue.text()).toContain('重试')

    await wrapper.get('[data-testid="kb-overwrite-btn"]').trigger('click')
    const overwriteInput = wrapper.get(
      'input[type="file"]:not([data-testid="kb-upload-doc-input"])',
    )
    const emptyFile = new File([], 'guide.md')
    Object.defineProperty(overwriteInput.element, 'files', {
      value: [emptyFile],
      configurable: true,
    })
    await overwriteInput.trigger('change')
    await flushPromises()

    expect(apiMocks.uploadKbFileContent).not.toHaveBeenCalled()
    expect(uploaderMocks.toast).toHaveBeenCalledWith(
      expect.stringContaining('空文件不参与知识库索引'),
      'error',
    )

    uploaderState.tasks = []
    wrapper.unmount()
  })

  it('clearFinishedSelectedKbTasks 正确移除已结束任务并保留失败任务', async () => {
    apiMocks.getRagHealth.mockResolvedValue({ enabled: true, online: true, message: 'ok' })
    uploaderState.tasks = [
      {
        id: 't-done',
        fingerprint: 'fp-done',
        name: 'done.md',
        relativePath: '',
        size: 100,
        completedBytes: 100,
        uploadedChunks: 1,
        chunkTotal: 1,
        chunkStates: ['done'],
        hashProgress: 1,
        speed: 0,
        eta: 0,
        state: 'done',
        message: '完成',
        hash: '',
        targetKbId: 'kb-personal',
      },
      {
        id: 't-err',
        fingerprint: 'fp-err',
        name: 'err.md',
        relativePath: '',
        size: 100,
        completedBytes: 0,
        uploadedChunks: 0,
        chunkTotal: 1,
        chunkStates: ['pending'],
        hashProgress: 0,
        speed: 0,
        eta: 0,
        state: 'error',
        message: '失败',
        hash: '',
        targetKbId: 'kb-personal',
      },
    ]

    const wrapper = mount(KnowledgeBaseView)
    await flushPromises()
    await wrapper.get('[data-testid="kb-tab-docs"]').trigger('click')
    await flushPromises()

    const clearBtn = wrapper.find('.kb-queue-head button')
    expect(clearBtn.exists()).toBe(true)
    await clearBtn.trigger('click')
    await flushPromises()

    expect(uploaderState.tasks.map((t) => t.id)).toEqual(['t-err'])
    uploaderState.tasks = []
    wrapper.unmount()
  })

  it('切换会话会中止进行中的流式问答并阻止迟到分片污染新会话', async () => {
    apiMocks.getRagHealth.mockResolvedValue({ enabled: true, online: true, message: 'ok' })
    apiMocks.listRagSessions.mockResolvedValue([
      { sessionId: 's-1', title: '会话一', kbIds: ['kb-personal'] },
      { sessionId: 's-2', title: '会话二', kbIds: ['kb-personal'] },
    ])
    apiMocks.listRagMessages.mockImplementation(async (sid) =>
      sid === 's-2' ? [{ id: 'm-2', role: 'assistant', content: '会话二原消息' }] : [],
    )

    let capturedSignal = null
    let capturedOnEvent = null
    let resolveStream
    apiMocks.streamRagChat.mockImplementation((_req, { signal, onEvent }) => {
      capturedSignal = signal
      capturedOnEvent = onEvent
      return new Promise((resolve) => {
        resolveStream = resolve
      })
    })

    const wrapper = mount(KnowledgeBaseView)
    await flushPromises()

    await wrapper.get('[data-testid="rag-chat-input"]').setValue('旧问题')
    await wrapper.get('form.chat-composer').trigger('submit')
    await flushPromises()

    expect(capturedSignal.aborted).toBe(false)

    // 切换到会话二
    const chips = wrapper.findAll('button.session-chip')
    await chips[1].trigger('click')
    await flushPromises()

    expect(capturedSignal.aborted).toBe(true)
    // 迟到的 session / citations / delta / error / done 事件均不能污染新会话
    capturedOnEvent('session', { sessionId: 's-1' })
    capturedOnEvent('citations', [
      { index: 1, kbId: 'kb-personal', fileId: 'f-1', fileName: 'leak.md' },
    ])
    capturedOnEvent('delta', { content: '污染内容' })
    capturedOnEvent('error', { message: '污染错误' })
    capturedOnEvent('done', { retrievalMode: 'HYBRID' })
    resolveStream()
    await flushPromises()

    const chatText = wrapper.get('[data-testid="rag-chat-messages"]').text()
    expect(chatText).toContain('会话二原消息')
    expect(chatText).not.toContain('污染内容')
    expect(chatText).not.toContain('leak.md')
    expect(chatText).not.toContain('污染错误')
    wrapper.unmount()
  })

  it('聊天 Markdown 渲染分隔线与白名单 http/https 外链，并支持预览弹窗下载和删除团队库二次确认', async () => {
    apiMocks.getRagHealth.mockResolvedValue({ enabled: true, online: true, message: 'ok' })
    apiMocks.listKbs.mockResolvedValue([
      {
        kbId: 'kb-team',
        name: '团队库',
        description: '',
        spaceType: 'TEAM',
        ownerId: 1,
        ownerUsername: 'alice',
        myRole: 'ADMIN',
        autoFolders: [],
        fileCount: 1,
        searchableCount: 1,
      },
    ])
    apiMocks.listKbMembers.mockResolvedValue([])
    apiMocks.listRagSessions.mockResolvedValue([
      { sessionId: 's-md', title: 'MD', kbIds: ['kb-team'] },
    ])
    apiMocks.listRagMessages.mockResolvedValue([
      {
        id: 'a-md',
        role: 'assistant',
        content: '见 [官网](https://example.com) 与 [锚点](#top)\n\n---',
      },
    ])

    const confirmSpy = vi.spyOn(window, 'confirm').mockReturnValue(false)
    const wrapper = mount(KnowledgeBaseView)
    await flushPromises()

    const mdBody = wrapper.find('.markdown-body')
    expect(mdBody.find('hr.md-hr').exists()).toBe(true)
    const links = mdBody.findAll('a')
    expect(links).toHaveLength(1)
    expect(links[0].attributes('href')).toBe('https://example.com')
    expect(links[0].attributes('target')).toBe('_blank')
    expect(links[0].attributes('rel')).toBe('noopener noreferrer')

    // 删除团队知识库需二次确认
    await wrapper.get('[data-testid="kb-tab-docs"]').trigger('click')
    await flushPromises()
    const deleteKbBtn = wrapper.find('.docs-actions .btn-danger')
    await deleteKbBtn.trigger('click')
    expect(confirmSpy).toHaveBeenCalledTimes(1)
    expect(apiMocks.deleteKb).not.toHaveBeenCalled()

    confirmSpy.mockReturnValue(true)
    apiMocks.deleteKb.mockResolvedValue({})
    apiMocks.listKbs.mockResolvedValue([])
    await deleteKbBtn.trigger('click')
    await flushPromises()
    expect(apiMocks.deleteKb).toHaveBeenCalledWith('kb-team')

    confirmSpy.mockRestore()
    wrapper.unmount()
  })
})
