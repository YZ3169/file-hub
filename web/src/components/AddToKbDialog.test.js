import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import AddToKbDialog from './AddToKbDialog.vue'

const apiMocks = vi.hoisted(() => ({
  listKbs: vi.fn(),
  bindKbFiles: vi.fn(),
}))

const uploaderMocks = vi.hoisted(() => ({
  toast: vi.fn(),
}))

vi.mock('../lib/api', () => apiMocks)
vi.mock('../stores/uploader', () => ({
  toast: uploaderMocks.toast,
}))

describe('AddToKbDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    apiMocks.listKbs.mockResolvedValue([
      { kbId: 'kb-p', name: '个人知识库', spaceType: 'PERSONAL', myRole: 'ADMIN' },
    ])
  })

  it('全部文件被跳过时提示错误并保持弹窗不关闭', async () => {
    apiMocks.bindKbFiles.mockResolvedValue({ bound: 0, skipped: 1 })

    const wrapper = mount(AddToKbDialog, {
      props: { fileIds: ['f-mp4'], label: 'demo.mp4' },
    })
    await flushPromises()

    await wrapper.get('[data-testid="add-to-kb-submit"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('.state.error').text()).toContain('不支持知识库索引')
    expect(uploaderMocks.toast).toHaveBeenCalledWith(
      expect.stringContaining('不支持知识库索引'),
      'error',
    )
    expect(wrapper.emitted('done')).toBeUndefined()
    expect(wrapper.emitted('close')).toBeUndefined()
  })

  it('部分成功部分跳过时提示警告并关闭弹窗', async () => {
    apiMocks.bindKbFiles.mockResolvedValue({ bound: 1, skipped: 1 })

    const wrapper = mount(AddToKbDialog, {
      props: { fileIds: ['f-md', 'f-mp4'], label: '已选 2 个文件' },
    })
    await flushPromises()

    await wrapper.get('[data-testid="add-to-kb-submit"]').trigger('click')
    await flushPromises()

    expect(uploaderMocks.toast).toHaveBeenCalledWith(expect.stringContaining('另有 1 个'), 'warn')
    expect(wrapper.emitted('done')).toHaveLength(1)
    expect(wrapper.emitted('close')).toHaveLength(1)
    wrapper.unmount()
  })

  it('打开后直接按 Esc 即可关闭弹窗', async () => {
    const wrapper = mount(AddToKbDialog, {
      props: { fileIds: ['f-1'], label: 'doc.md' },
    })
    await flushPromises()

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    expect(wrapper.emitted('close')).toHaveLength(1)
    wrapper.unmount()
  })
})
