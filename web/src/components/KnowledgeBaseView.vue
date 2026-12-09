<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import BaseIcon from './BaseIcon.vue'
import ChatConfigDialog from './ChatConfigDialog.vue'
import FilePreviewDialog from './FilePreviewDialog.vue'
import FileTextEditorDialog from './FileTextEditorDialog.vue'
import TaskCard from './TaskCard.vue'
import {
  createKb,
  createKbPreviewTicket,
  createRagSession,
  decideEditGrant,
  deleteKb,
  deleteRagSession,
  getRagHealth,
  grantKbEdit,
  listKbFileGrants,
  listKbFiles,
  listKbMembers,
  listKbs,
  listPendingEditGrants,
  listRagMessages,
  listRagSessions,
  reindexKb,
  removeKbMember,
  requestKbEdit,
  revokeEditGrant,
  searchRag,
  streamRagChat,
  unbindKbFile,
  updateKb,
  uploadKbFileContent,
  upsertKbMember,
} from '../lib/api'
import { auth } from '../lib/auth'
import { formatBytes } from '../lib/format'
import { parseMarkdown } from '../lib/markdown'
import { addFiles, removeTask, state, toast } from '../stores/uploader'

const emit = defineEmits(['pending-count-change'])

const health = ref({
  enabled: true,
  online: false,
  qdrantMode: '',
  embeddingModel: '',
  chatModel: '',
  embeddingConfigured: false,
  chatConfigured: false,
  message: '正在探测 RAG 服务…',
})
const kbs = ref([])
const selectedKbId = ref('')
const activeTab = ref('chat')
const showChatConfig = ref(false)
const canConfigureChat = computed(() => auth.user?.role === 'ADMIN')

function onChatConfigSaved(reset) {
  showChatConfig.value = false
  toast(reset ? '已恢复服务器默认配置' : 'AI 模型设置已生效', 'success')
  refreshHealth()
}

const kbFiles = ref([])
const kbMembers = ref([])
const loadingFiles = ref(false)

// 新建知识库
const showCreateKb = ref(false)
const newKbName = ref('')
const newKbDesc = ref('')
const newKbType = ref('TEAM')
const creatingKb = ref(false)

// 自动目录设置
const autoFoldersInput = ref('')
const savingKbMeta = ref(false)

// 成员管理
const memberUsername = ref('')
const memberRole = ref('VIEWER')

// 审批与主动授权
const pendingGrants = ref([])
const showPendingModal = ref(false)
const grantModalFile = ref(null)
const fileGrants = ref([])
const grantTargetUser = ref('')
const grantReason = ref('')
const requestingFile = ref(null)
const requestReason = ref('')

// 原文预览与在线编辑
const previewTarget = ref(null)
const editorTarget = ref(null)
const creatingDoc = ref(false)
const overwriteInput = ref(null)
const overwriteTargetFile = ref(null)
const kbUploadInput = ref(null)

// 多轮对话
const sessions = ref([])
const activeSessionId = ref('')
const messages = ref([])
const selectedChatKbIds = ref([])
const chatInput = ref('')
const streaming = ref(false)
let chatAbort = null

// 混合检索
const searchQuery = ref('')
const searchHits = ref([])
const searchMode = ref('')
const searching = ref(false)

const selectedKb = computed(() => kbs.value.find((k) => k.kbId === selectedKbId.value) || null)
const previewEditableFile = computed(() => {
  const target = previewTarget.value
  if (!target?.file?.fileId || !target.kbId || target.kbId !== selectedKbId.value) return null
  const found = kbFiles.value.find((item) => item.fileId === target.file.fileId)
  return found && found.canEdit && found.textEditable ? found : null
})
const canWriteSelectedKb = computed(
  () => selectedKb.value && ['ADMIN', 'EDITOR'].includes(selectedKb.value.myRole),
)
const isAdminSelectedKb = computed(() => selectedKb.value && selectedKb.value.myRole === 'ADMIN')
const uploadingSelectedKbCount = computed(() => {
  const kbId = selectedKb.value?.kbId
  if (!kbId) return 0
  return (state.tasks || []).filter(
    (t) =>
      t.targetKbId === kbId &&
      ['queued', 'hashing', 'checking', 'uploading', 'merging'].includes(t.state),
  ).length
})
const kbUploadAccept = computed(() =>
  (state.config?.ragAllowedExtensions || []).map((ext) => `.${ext}`).join(','),
)
const selectedKbTasks = computed(() => {
  const kbId = selectedKb.value?.kbId
  if (!kbId) return []
  return (state.tasks || []).filter((t) => t.targetKbId === kbId)
})
const hasFinishedSelectedKbTasks = computed(() =>
  selectedKbTasks.value.some((t) => ['done', 'instant', 'canceled'].includes(t.state)),
)

const STATUS_LABELS = {
  PENDING: '待索引',
  INDEXING: '索引中',
  FTS_ONLY: '仅全文（可检索）',
  READY: '已就绪',
  FAILED: '索引失败',
  SKIPPED: '已跳过',
}

let unmounted = false
let kbsSeq = 0
let kbDetailSeq = 0
let sessionSeq = 0
let searchSeq = 0
let grantSeq = 0

async function refreshHealth() {
  try {
    const res = await getRagHealth()
    if (unmounted) return
    health.value = res
  } catch (e) {
    if (unmounted) return
    health.value = {
      enabled: true,
      online: false,
      qdrantMode: '',
      embeddingModel: '',
      chatModel: '',
      embeddingConfigured: false,
      chatConfigured: false,
      message: e.message || 'RAG 服务未连接',
    }
  }
}

async function loadKbs() {
  const seq = ++kbsSeq
  try {
    const list = await listKbs()
    if (unmounted || seq !== kbsSeq) return
    kbs.value = list
    if (!selectedKbId.value && kbs.value.length > 0) {
      selectedKbId.value = kbs.value[0].kbId
    } else if (selectedKbId.value && !kbs.value.some((k) => k.kbId === selectedKbId.value)) {
      selectedKbId.value = kbs.value[0]?.kbId || ''
    }
    const validIds = new Set(kbs.value.map((k) => k.kbId))
    selectedChatKbIds.value = selectedChatKbIds.value.filter((id) => validIds.has(id))
    if (!selectedChatKbIds.value.length && kbs.value.length > 0) {
      selectedChatKbIds.value = kbs.value.map((k) => k.kbId)
    }
  } catch (e) {
    if (unmounted || seq !== kbsSeq) return
    toast(e.message || '加载知识库列表失败', 'error')
  }
}

let pollTimer = null

function clearPollTimer() {
  if (pollTimer) {
    clearTimeout(pollTimer)
    pollTimer = null
  }
}

function scheduleIndexPoll(seq = kbDetailSeq, expectedKbId = selectedKb.value?.kbId) {
  clearPollTimer()
  if (
    unmounted ||
    activeTab.value !== 'docs' ||
    !expectedKbId ||
    selectedKbId.value !== expectedKbId
  ) {
    return
  }
  const hasPending = kbFiles.value.some(
    (f) => f.indexStatus === 'PENDING' || f.indexStatus === 'INDEXING',
  )
  if (!hasPending) return
  pollTimer = setTimeout(async () => {
    pollTimer = null
    if (
      unmounted ||
      activeTab.value !== 'docs' ||
      selectedKbId.value !== expectedKbId ||
      seq !== kbDetailSeq
    ) {
      return
    }
    try {
      const files = await listKbFiles(expectedKbId)
      if (
        unmounted ||
        activeTab.value !== 'docs' ||
        selectedKbId.value !== expectedKbId ||
        seq !== kbDetailSeq
      ) {
        return
      }
      kbFiles.value = files
      scheduleIndexPoll(seq, expectedKbId)
    } catch {
      // ignore transient poll error
    }
  }, 3000)
}

async function loadSelectedKbDetails() {
  clearPollTimer()
  const seq = ++kbDetailSeq
  const kb = selectedKb.value
  if (!kb) {
    kbFiles.value = []
    kbMembers.value = []
    loadingFiles.value = false
    return
  }
  const targetKbId = kb.kbId
  const isTeamSpace = kb.spaceType === 'TEAM'
  autoFoldersInput.value = (kb.autoFolders || []).join('\n')
  loadingFiles.value = true
  try {
    const files = await listKbFiles(targetKbId)
    if (unmounted || seq !== kbDetailSeq) return
    kbFiles.value = files
    if (isTeamSpace) {
      const members = await listKbMembers(targetKbId)
      if (unmounted || seq !== kbDetailSeq) return
      kbMembers.value = members
    } else {
      kbMembers.value = []
    }
    scheduleIndexPoll(seq, targetKbId)
  } catch (e) {
    if (unmounted || seq !== kbDetailSeq) return
    toast(e.message || '加载知识库内容失败', 'warn')
  } finally {
    if (!unmounted && seq === kbDetailSeq) {
      loadingFiles.value = false
    }
  }
}

async function loadPendingGrants() {
  try {
    const list = await listPendingEditGrants()
    if (unmounted) return
    pendingGrants.value = list
    emit('pending-count-change', pendingGrants.value.length)
  } catch {
    if (unmounted) return
    pendingGrants.value = []
  }
}

async function loadSessions() {
  try {
    const list = await listRagSessions()
    if (unmounted) return
    sessions.value = list
    if (sessions.value.length > 0 && !activeSessionId.value) {
      await selectSession(sessions.value[0].sessionId)
    }
  } catch (e) {
    if (unmounted) return
    toast(e.message || '加载对话列表失败', 'error')
  }
}

async function selectSession(sessionId) {
  chatAbort?.abort()
  chatAbort = null
  streaming.value = false
  const seq = ++sessionSeq
  activeSessionId.value = sessionId
  messages.value = []
  const s = sessions.value.find((item) => item.sessionId === sessionId)
  if (s) {
    if (Array.isArray(s.kbIds) && s.kbIds.length) {
      selectedChatKbIds.value = s.kbIds.filter((id) => kbs.value.some((k) => k.kbId === id))
    }
  }
  try {
    const list = await listRagMessages(sessionId)
    if (unmounted || seq !== sessionSeq) return
    messages.value = list
  } catch (e) {
    if (unmounted || seq !== sessionSeq) return
    toast(e.message || '加载会话消息失败', 'error')
  }
}

async function startNewSession() {
  chatAbort?.abort()
  chatAbort = null
  streaming.value = false
  const seq = ++sessionSeq
  try {
    const created = await createRagSession({
      title: '新对话',
      kbIds: selectedChatKbIds.value,
      strictMode: true,
    })
    if (unmounted || seq !== sessionSeq) return
    sessions.value = [created, ...sessions.value]
    activeSessionId.value = created.sessionId
    messages.value = []
  } catch (e) {
    if (unmounted || seq !== sessionSeq) return
    toast(e.message || '新建对话失败', 'error')
  }
}

async function removeSession(sessionId) {
  const deletingActive = activeSessionId.value === sessionId
  if (deletingActive) {
    chatAbort?.abort()
    chatAbort = null
    streaming.value = false
  }
  const seq = deletingActive ? ++sessionSeq : sessionSeq
  try {
    await deleteRagSession(sessionId)
    if (unmounted || (deletingActive && seq !== sessionSeq)) return
    sessions.value = sessions.value.filter((s) => s.sessionId !== sessionId)
    if (activeSessionId.value === sessionId) {
      activeSessionId.value = ''
      messages.value = []
      if (sessions.value.length > 0) {
        await selectSession(sessions.value[0].sessionId)
      }
    }
  } catch (e) {
    if (unmounted || (deletingActive && seq !== sessionSeq)) return
    toast(e.message || '删除会话失败', 'error')
  }
}

async function submitCreateKb() {
  if (!newKbName.value.trim()) return
  creatingKb.value = true
  try {
    const created = await createKb({
      name: newKbName.value.trim(),
      description: newKbDesc.value.trim(),
      spaceType: newKbType.value,
    })
    newKbName.value = ''
    newKbDesc.value = ''
    showCreateKb.value = false
    await loadKbs()
    selectedKbId.value = created.kbId
    if (!selectedChatKbIds.value.includes(created.kbId)) {
      selectedChatKbIds.value = [...selectedChatKbIds.value, created.kbId]
    }
    toast('知识库已创建', 'success')
  } catch (e) {
    toast(e.message || '创建失败', 'error')
  } finally {
    creatingKb.value = false
  }
}

async function saveAutoFolders() {
  if (!selectedKb.value) return
  savingKbMeta.value = true
  try {
    const folders = autoFoldersInput.value
      .split(/[\n,]/)
      .map((s) => s.trim())
      .filter(Boolean)
    await updateKb(selectedKb.value.kbId, { autoFolders: folders })
    await loadKbs()
    toast('自动同步目录已更新', 'success')
  } catch (e) {
    toast(e.message || '保存自动目录失败', 'error')
  } finally {
    savingKbMeta.value = false
  }
}

async function removeSelectedKb() {
  if (!selectedKb.value) return
  const kbId = selectedKb.value.kbId
  const kbName = selectedKb.value.name
  if (!window.confirm(`确定删除知识库「${kbName}」吗？该操作将移除其绑定关系与索引数据。`)) {
    return
  }
  try {
    await deleteKb(kbId)
    if (unmounted) return
    toast('知识库已删除', 'success')
    selectedChatKbIds.value = selectedChatKbIds.value.filter((id) => id !== kbId)
    selectedKbId.value = ''
    await loadKbs()
  } catch (e) {
    if (unmounted) return
    toast(e.message || '删除知识库失败', 'error')
  }
}

async function addOrUpdateMember() {
  if (!selectedKb.value || !memberUsername.value.trim()) return
  try {
    await upsertKbMember(selectedKb.value.kbId, memberUsername.value.trim(), memberRole.value)
    memberUsername.value = ''
    kbMembers.value = await listKbMembers(selectedKb.value.kbId)
    toast('成员权限已更新', 'success')
  } catch (e) {
    toast(e.message || '操作失败', 'error')
  }
}

async function removeMember(userId) {
  if (!selectedKb.value) return
  try {
    await removeKbMember(selectedKb.value.kbId, userId)
    kbMembers.value = await listKbMembers(selectedKb.value.kbId)
    toast('已移除成员', 'success')
  } catch (e) {
    toast(e.message || '移除失败', 'error')
  }
}

async function triggerReindex(fileId = null) {
  if (!selectedKb.value) return
  try {
    const res = await reindexKb(selectedKb.value.kbId, fileId)
    toast(`已加入重索引队列（${res.queued} 项）`, 'success')
    await loadSelectedKbDetails()
  } catch (e) {
    toast(e.message || '触发重索引失败', 'error')
  }
}

async function unbindFile(fileId) {
  if (!selectedKb.value) return
  try {
    await unbindKbFile(selectedKb.value.kbId, fileId)
    await loadSelectedKbDetails()
    await loadKbs()
    toast('已从知识库移除该文件', 'success')
  } catch (e) {
    toast(e.message || '移除失败', 'error')
  }
}

async function openPreview(
  kbId,
  fileId,
  fileName,
  relativePath = '',
  pageNo = null,
  fileSize = null,
) {
  try {
    const ticket = await createKbPreviewTicket(kbId, fileId)
    if (unmounted) return
    previewTarget.value = {
      kbId,
      file: {
        fileId,
        fileName,
        relativePath,
        ...(fileSize !== null && fileSize !== undefined ? { fileSize } : {}),
      },
      directUrl: ticket.url,
      pageNo: pageNo || null,
    }
  } catch (e) {
    if (unmounted) return
    toast(e.message || '无法预览该文件', 'error')
  }
}

async function downloadPreviewTarget() {
  const target = previewTarget.value
  if (!target) return
  try {
    let url = target.directUrl || ''
    if (!url && target.kbId && target.file?.fileId) {
      const ticket = await createKbPreviewTicket(target.kbId, target.file.fileId)
      url = ticket.url
    }
    if (!url) return
    const parsed = new URL(url, window.location.origin)
    parsed.searchParams.delete('inline')
    parsed.hash = ''
    const a = document.createElement('a')
    a.href = `${parsed.pathname}${parsed.search}`
    a.download = target.file?.fileName || ''
    a.rel = 'noopener'
    document.body.appendChild(a)
    a.click()
    a.remove()
  } catch (e) {
    toast(e.message || '下载文件失败', 'error')
  }
}

async function submitEditRequest() {
  if (!selectedKb.value || !requestingFile.value) return
  try {
    await requestKbEdit(
      selectedKb.value.kbId,
      requestingFile.value.fileId,
      requestReason.value.trim(),
    )
    requestingFile.value = null
    requestReason.value = ''
    await loadSelectedKbDetails()
    toast('编辑权限申请已发送给文件所有者', 'success')
  } catch (e) {
    toast(e.message || '申请失败', 'error')
  }
}

async function openGrantModal(file) {
  const kbId = selectedKb.value?.kbId
  if (!kbId) return
  const seq = ++grantSeq
  grantModalFile.value = file
  grantTargetUser.value = ''
  grantReason.value = ''
  fileGrants.value = []
  try {
    const grants = await listKbFileGrants(kbId, file.fileId)
    if (unmounted || seq !== grantSeq) return
    fileGrants.value = grants
  } catch (e) {
    if (unmounted || seq !== grantSeq) return
    toast(e.message || '加载编辑授权列表失败', 'error')
  }
}

async function submitProactiveGrant() {
  if (!grantModalFile.value || !grantTargetUser.value.trim()) return
  try {
    await grantKbEdit(
      selectedKb.value.kbId,
      grantModalFile.value.fileId,
      grantTargetUser.value.trim(),
      grantReason.value.trim(),
    )
    grantTargetUser.value = ''
    grantReason.value = ''
    fileGrants.value = await listKbFileGrants(selectedKb.value.kbId, grantModalFile.value.fileId)
    toast('已授权成员编辑该文档', 'success')
  } catch (e) {
    toast(e.message || '授权失败', 'error')
  }
}

async function handleRevokeGrant(grantId) {
  try {
    await revokeEditGrant(grantId)
    if (grantModalFile.value && selectedKb.value) {
      fileGrants.value = await listKbFileGrants(selectedKb.value.kbId, grantModalFile.value.fileId)
    }
    toast('已撤销编辑授权', 'success')
  } catch (e) {
    toast(e.message || '撤销失败', 'error')
  }
}

async function handleDecideGrant(grantId, approve) {
  try {
    await decideEditGrant(grantId, approve)
    await loadPendingGrants()
    await loadSelectedKbDetails()
    toast(approve ? '已批准编辑权限' : '已拒绝申请', 'success')
  } catch (e) {
    toast(e.message || '审批失败', 'error')
  }
}

function triggerOverwrite(file) {
  overwriteTargetFile.value = file
  overwriteInput.value?.click()
}

function triggerKbUpload() {
  kbUploadInput.value?.click()
}

function openEditorFromPreview() {
  const editable = previewEditableFile.value
  previewTarget.value = null
  if (editable) {
    editorTarget.value = editable
  }
}

async function onKbEditorSaved() {
  await loadKbs()
  await loadSelectedKbDetails()
}

function onKbUploadPicked(event) {
  const files = Array.from(event.target.files || [])
  event.target.value = ''
  if (!files.length || !selectedKb.value) return
  const kb = selectedKb.value
  addFiles(files, {
    targetKbId: kb.kbId,
    targetKbName: kb.name,
    onBound: async () => {
      if (unmounted) return
      await loadKbs()
      if (!unmounted && selectedKbId.value === kb.kbId) {
        await loadSelectedKbDetails()
      }
    },
  })
  toast(`已加入上传队列（${files.length} 个文件），上传完成后自动入库到「${kb.name}」`, 'info')
}

function clearFinishedSelectedKbTasks() {
  for (const t of [...selectedKbTasks.value]) {
    if (['done', 'instant', 'canceled'].includes(t.state)) {
      removeTask(t)
    }
  }
}

async function onOverwriteSelected(event) {
  const file = event.target.files?.[0]
  event.target.value = ''
  if (!file || !overwriteTargetFile.value || !selectedKb.value) return
  if (!file.size || file.size <= 0) {
    toast('覆盖上传失败：空文件不参与知识库索引', 'error')
    overwriteTargetFile.value = null
    return
  }
  const maxBytes = state.config?.ragMaxIndexFileBytes || 50 * 1024 * 1024
  if (file.size > maxBytes) {
    toast(`覆盖上传失败：文件大小超过知识库索引上限（${formatBytes(maxBytes)}）`, 'error')
    overwriteTargetFile.value = null
    return
  }
  try {
    await uploadKbFileContent(
      selectedKb.value.kbId,
      overwriteTargetFile.value.fileId,
      file,
      overwriteTargetFile.value.fileHash || null,
    )
    toast('新版本已覆盖上传并自动重索引', 'success')
    await loadSelectedKbDetails()
  } catch (e) {
    toast(e.message || '覆盖上传失败', 'error')
  } finally {
    overwriteTargetFile.value = null
  }
}

async function runSearch() {
  if (!searchQuery.value.trim()) return
  const seq = ++searchSeq
  searching.value = true
  try {
    const hits = await searchRag({
      query: searchQuery.value.trim(),
      kbIds: selectedChatKbIds.value,
      topK: 8,
    })
    if (unmounted || seq !== searchSeq) return
    searchHits.value = hits
    searchMode.value = hits[0]?.retrievalMode || 'HYBRID'
  } catch (e) {
    if (unmounted || seq !== searchSeq) return
    toast(e.message || '检索失败', 'error')
  } finally {
    if (!unmounted && seq === searchSeq) {
      searching.value = false
    }
  }
}

async function sendChat() {
  const q = chatInput.value.trim()
  if (!q || streaming.value) return
  if (!selectedChatKbIds.value.length) {
    toast('请先勾选至少一个知识库', 'warn')
    return
  }
  chatInput.value = ''
  const turnSeq = ++sessionSeq
  let boundSessionId = activeSessionId.value || ''
  const userMsg = { id: `u-${Date.now()}`, role: 'user', content: q, citations: [] }
  const assistantMsg = reactive({
    id: `a-${Date.now()}`,
    role: 'assistant',
    content: '',
    citations: [],
    retrievalMode: '',
  })
  messages.value = [...messages.value, userMsg, assistantMsg]
  streaming.value = true
  const abortController = new AbortController()
  chatAbort = abortController
  const isActiveTurn = () =>
    !unmounted &&
    !abortController.signal.aborted &&
    turnSeq === sessionSeq &&
    (!boundSessionId || activeSessionId.value === boundSessionId) &&
    messages.value.includes(assistantMsg)

  try {
    await streamRagChat(
      {
        sessionId: activeSessionId.value || null,
        query: q,
        kbIds: selectedChatKbIds.value,
        strictMode: true,
        topK: 6,
      },
      {
        signal: abortController.signal,
        onEvent: (eventName, data) => {
          if (!isActiveTurn()) return
          if (eventName === 'session' && data?.sessionId) {
            boundSessionId = data.sessionId
            activeSessionId.value = data.sessionId
          } else if (eventName === 'citations' && Array.isArray(data)) {
            assistantMsg.citations = data
            if (data[0]?.retrievalMode) assistantMsg.retrievalMode = data[0].retrievalMode
          } else if (eventName === 'delta' && data?.content) {
            assistantMsg.content += data.content
          } else if (eventName === 'done') {
            if (data?.retrievalMode) assistantMsg.retrievalMode = data.retrievalMode
          } else if (eventName === 'error' && data?.message) {
            assistantMsg.content += (assistantMsg.content ? '\n\n' : '') + `> 错误：${data.message}`
          }
        },
      },
    )
    if (!unmounted && turnSeq === sessionSeq) {
      try {
        const nextSessions = await listRagSessions()
        if (!unmounted && turnSeq === sessionSeq) {
          sessions.value = nextSessions
        }
      } catch {
        // ignore transient session list refresh failure
      }
    }
  } catch (e) {
    if (!isActiveTurn()) return
    if (e.name !== 'AbortError') {
      assistantMsg.content = assistantMsg.content || `提问失败：${e.message || '服务暂不可用'}`
      toast(e.message || '问答中断', 'warn')
    }
  } finally {
    if (!unmounted && chatAbort === abortController) {
      streaming.value = false
      chatAbort = null
    }
  }
}

function stopChat() {
  chatAbort?.abort()
}

function renderMd(content) {
  return parseMarkdown(content || '')
}

function isHttpLink(href) {
  return typeof href === 'string' && /^https?:\/\//i.test(href.trim())
}

function onWindowKeyDown(event) {
  if (event.key !== 'Escape') return
  if (previewTarget.value || editorTarget.value) return
  if (requestingFile.value) {
    event.preventDefault()
    requestingFile.value = null
  } else if (grantModalFile.value) {
    event.preventDefault()
    grantModalFile.value = null
  } else if (showPendingModal.value) {
    event.preventDefault()
    showPendingModal.value = false
  }
}

watch(selectedKbId, () => {
  loadSelectedKbDetails()
})

watch(activeTab, (tab) => {
  if (tab === 'docs') {
    scheduleIndexPoll()
  } else {
    clearPollTimer()
  }
})

onMounted(async () => {
  window.addEventListener('keydown', onWindowKeyDown)
  await Promise.allSettled([refreshHealth(), loadKbs(), loadPendingGrants(), loadSessions()])
  if (!unmounted) {
    await loadSelectedKbDetails()
  }
})

onBeforeUnmount(() => {
  unmounted = true
  clearPollTimer()
  chatAbort?.abort()
  chatAbort = null
  window.removeEventListener('keydown', onWindowKeyDown)
})
</script>

<template>
  <div class="kb-workspace" data-testid="kb-workspace">
    <div v-if="!health.online" class="kb-offline-banner" data-testid="rag-offline-banner">
      <BaseIcon name="alert" :size="16" />
      <span>{{ health.message }}</span>
      <button class="btn btn-ghost btn-sm" type="button" @click="refreshHealth">
        <BaseIcon name="refresh" :size="14" /> 重试探测
      </button>
    </div>
    <div v-else class="kb-online-banner" data-testid="rag-online-banner">
      <span class="dot-ok"></span>
      <span>
        RAG 已连接 · 对话：{{ health.chatConfigured ? health.chatModel : '未配置' }} · 向量：{{
          health.embeddingConfigured ? health.embeddingModel : '未配置（仅全文）'
        }}
        · 重排序：{{ health.rerankModel || '未启用' }}
      </span>
      <span v-if="health.privateMode" class="private-badge"
        ><BaseIcon name="shield" :size="14" />完全私有模式</span
      >
      <button
        v-if="canConfigureChat"
        class="btn btn-sm"
        :class="health.chatConfigured ? 'btn-ghost' : 'btn-primary'"
        type="button"
        data-testid="chat-config-open"
        @click="showChatConfig = true"
      >
        <BaseIcon name="key" :size="14" />
        {{ health.chatConfigured ? 'AI 模型配置中心' : 'AI 模型配置中心 · 配置 API Key' }}
      </button>
      <span v-else-if="!health.chatConfigured" class="config-hint"
        >请联系系统管理员配置对话模型</span
      >
      <button
        v-if="pendingGrants.length"
        class="btn btn-primary btn-sm"
        type="button"
        data-testid="pending-grants-btn"
        @click="showPendingModal = true"
      >
        待审批编辑 ({{ pendingGrants.length }})
      </button>
    </div>

    <div class="kb-layout">
      <aside class="kb-sidebar">
        <div class="sidebar-head">
          <h3>知识库空间</h3>
          <button
            class="btn btn-primary btn-sm"
            type="button"
            data-testid="new-kb-button"
            @click="showCreateKb = !showCreateKb"
          >
            + 新建
          </button>
        </div>

        <form v-if="showCreateKb" class="create-kb-form" @submit.prevent="submitCreateKb">
          <input
            v-model="newKbName"
            type="text"
            placeholder="知识库名称"
            required
            data-testid="new-kb-name"
          />
          <input v-model="newKbDesc" type="text" placeholder="简介（可选）" />
          <select v-model="newKbType">
            <option value="TEAM">团队知识库</option>
            <option value="PERSONAL">个人知识库</option>
          </select>
          <div class="form-row">
            <button class="btn btn-primary btn-sm" type="submit" :disabled="creatingKb">
              创建
            </button>
            <button class="btn btn-ghost btn-sm" type="button" @click="showCreateKb = false">
              取消
            </button>
          </div>
        </form>

        <ul class="kb-list">
          <li v-for="kb in kbs" :key="kb.kbId">
            <button
              type="button"
              class="kb-item"
              :class="{ active: kb.kbId === selectedKbId }"
              @click="selectedKbId = kb.kbId"
            >
              <div class="kb-item-title">
                <strong>{{ kb.name }}</strong>
                <span class="kb-badge">{{ kb.spaceType === 'PERSONAL' ? '个人' : '团队' }}</span>
              </div>
              <small>{{ kb.searchableCount }}/{{ kb.fileCount }} 可检索 · {{ kb.myRole }}</small>
            </button>
          </li>
        </ul>

        <button
          v-if="pendingGrants.length && !health.online"
          class="btn btn-ghost btn-sm"
          type="button"
          data-testid="pending-grants-btn"
          @click="showPendingModal = true"
        >
          待审批编辑 ({{ pendingGrants.length }})
        </button>
      </aside>

      <section class="kb-main">
        <nav class="kb-tabs" aria-label="知识库功能页签">
          <button
            type="button"
            class="tab-btn"
            :class="{ active: activeTab === 'chat' }"
            data-testid="kb-tab-chat"
            @click="activeTab = 'chat'"
          >
            <BaseIcon name="spark" :size="15" /> AI 问答
          </button>
          <button
            type="button"
            class="tab-btn"
            :class="{ active: activeTab === 'search' }"
            data-testid="kb-tab-search"
            @click="activeTab = 'search'"
          >
            <BaseIcon name="search" :size="15" /> 混合检索
          </button>
          <button
            type="button"
            class="tab-btn"
            :class="{ active: activeTab === 'docs' }"
            data-testid="kb-tab-docs"
            @click="activeTab = 'docs'"
          >
            <BaseIcon name="folder" :size="15" /> 文档与权限
          </button>
        </nav>

        <!-- 1. AI 多轮问答 -->
        <div v-if="activeTab === 'chat'" class="chat-panel">
          <div class="chat-toolbar">
            <div class="session-strip">
              <button class="btn btn-ghost btn-sm" type="button" @click="startNewSession">
                + 新对话
              </button>
              <button
                v-for="s in sessions"
                :key="s.sessionId"
                type="button"
                class="session-chip"
                :class="{ active: s.sessionId === activeSessionId }"
                @click="selectSession(s.sessionId)"
              >
                <span>{{ s.title }}</span>
                <span class="del-x" title="删除会话" @click.stop="removeSession(s.sessionId)"
                  >×</span
                >
              </button>
            </div>
            <div class="scope-row">
              <span class="scope-label">问答范围：</span>
              <label v-for="kb in kbs" :key="kb.kbId" class="check-chip">
                <input v-model="selectedChatKbIds" type="checkbox" :value="kb.kbId" />
                <span>{{ kb.name }}</span>
              </label>
              <span class="check-chip strict-badge" data-testid="rag-strict-badge"
                >仅依据文档回答 · 无资料拒答</span
              >
            </div>
          </div>

          <div class="chat-messages" data-testid="rag-chat-messages">
            <div v-if="!messages.length" class="chat-empty">
              向选中的个人或团队知识库提问：回答严格依据已索引文档并附带原文引用，文档未覆盖的问题将直接拒答。
            </div>
            <div v-for="msg in messages" :key="msg.id" class="chat-msg" :class="msg.role">
              <div class="msg-role">
                {{ msg.role === 'user' ? '我' : '知识库助手' }}
                <span v-if="msg.retrievalMode" class="mode-tag">
                  {{ msg.retrievalMode === 'FTS_ONLY' ? '仅全文降级' : '混合检索' }}
                </span>
              </div>
              <div v-if="msg.role === 'user'" class="msg-text">{{ msg.content }}</div>
              <div v-else class="markdown-body">
                <template v-for="(block, bIdx) in renderMd(msg.content)" :key="bIdx">
                  <component :is="`h${block.level}`" v-if="block.type === 'heading'" class="md-h">
                    <template v-for="(run, rIdx) in block.runs" :key="rIdx">
                      <code v-if="run.type === 'code'" class="md-inline-code">{{ run.text }}</code>
                      <a
                        v-else-if="run.type === 'link' && isHttpLink(run.href)"
                        :href="run.href"
                        target="_blank"
                        rel="noopener noreferrer"
                        >{{ run.text }}</a
                      >
                      <strong v-else-if="run.type === 'strong'">{{ run.text }}</strong>
                      <em v-else-if="run.type === 'em'">{{ run.text }}</em>
                      <template v-else>{{ run.text }}</template>
                    </template>
                  </component>
                  <pre
                    v-else-if="block.type === 'code'"
                    class="md-code-block"
                  ><code>{{ block.text }}</code></pre>
                  <hr v-else-if="block.type === 'hr'" class="md-hr" />
                  <blockquote v-else-if="block.type === 'blockquote'" class="md-quote">
                    <template v-for="(run, rIdx) in block.runs" :key="rIdx">
                      <code v-if="run.type === 'code'" class="md-inline-code">{{ run.text }}</code>
                      <a
                        v-else-if="run.type === 'link' && isHttpLink(run.href)"
                        :href="run.href"
                        target="_blank"
                        rel="noopener noreferrer"
                        >{{ run.text }}</a
                      >
                      <strong v-else-if="run.type === 'strong'">{{ run.text }}</strong>
                      <em v-else-if="run.type === 'em'">{{ run.text }}</em>
                      <template v-else>{{ run.text }}</template>
                    </template>
                  </blockquote>
                  <ul v-else-if="block.type === 'ul'" class="md-list">
                    <li v-for="(item, lIdx) in block.items" :key="lIdx">
                      <template v-for="(run, rIdx) in item" :key="rIdx">
                        <code v-if="run.type === 'code'" class="md-inline-code">{{
                          run.text
                        }}</code>
                        <a
                          v-else-if="run.type === 'link' && isHttpLink(run.href)"
                          :href="run.href"
                          target="_blank"
                          rel="noopener noreferrer"
                          >{{ run.text }}</a
                        >
                        <strong v-else-if="run.type === 'strong'">{{ run.text }}</strong>
                        <em v-else-if="run.type === 'em'">{{ run.text }}</em>
                        <template v-else>{{ run.text }}</template>
                      </template>
                    </li>
                  </ul>
                  <ol v-else-if="block.type === 'ol'" class="md-list">
                    <li v-for="(item, lIdx) in block.items" :key="lIdx">
                      <template v-for="(run, rIdx) in item" :key="rIdx">
                        <code v-if="run.type === 'code'" class="md-inline-code">{{
                          run.text
                        }}</code>
                        <a
                          v-else-if="run.type === 'link' && isHttpLink(run.href)"
                          :href="run.href"
                          target="_blank"
                          rel="noopener noreferrer"
                          >{{ run.text }}</a
                        >
                        <strong v-else-if="run.type === 'strong'">{{ run.text }}</strong>
                        <em v-else-if="run.type === 'em'">{{ run.text }}</em>
                        <template v-else>{{ run.text }}</template>
                      </template>
                    </li>
                  </ol>
                  <p v-else class="md-p">
                    <template v-for="(run, rIdx) in block.runs" :key="rIdx">
                      <code v-if="run.type === 'code'" class="md-inline-code">{{ run.text }}</code>
                      <a
                        v-else-if="run.type === 'link' && isHttpLink(run.href)"
                        :href="run.href"
                        target="_blank"
                        rel="noopener noreferrer"
                        >{{ run.text }}</a
                      >
                      <strong v-else-if="run.type === 'strong'">{{ run.text }}</strong>
                      <em v-else-if="run.type === 'em'">{{ run.text }}</em>
                      <template v-else>{{ run.text }}</template>
                    </template>
                  </p>
                </template>
              </div>
              <div v-if="msg.citations?.length" class="citations-wrap">
                <button
                  v-for="cit in msg.citations"
                  :key="`${cit.fileId}-${cit.index}`"
                  type="button"
                  class="citation-pill"
                  data-testid="citation-pill"
                  @click="
                    openPreview(cit.kbId, cit.fileId, cit.fileName, cit.relativePath, cit.pageNo)
                  "
                >
                  [{{ cit.index }}] {{ cit.fileName }}{{ cit.pageNo ? ` · P${cit.pageNo}` : ''
                  }}{{ cit.heading ? ` · ${cit.heading}` : '' }}
                </button>
              </div>
            </div>
          </div>

          <form class="chat-composer" @submit.prevent="sendChat">
            <textarea
              v-model="chatInput"
              rows="2"
              placeholder="输入问题（Enter 发送，Shift+Enter 换行）…"
              data-testid="rag-chat-input"
              @keydown.enter.exact.prevent="sendChat"
            ></textarea>
            <button v-if="streaming" class="btn btn-danger btn-sm" type="button" @click="stopChat">
              停止
            </button>
            <button
              v-else
              class="btn btn-primary btn-sm"
              type="submit"
              :disabled="!chatInput.trim()"
              data-testid="rag-chat-send"
            >
              发送
            </button>
          </form>
        </div>

        <!-- 2. 混合检索 -->
        <div v-else-if="activeTab === 'search'" class="search-panel">
          <form class="search-bar" @submit.prevent="runSearch">
            <input
              v-model="searchQuery"
              type="search"
              placeholder="输入关键词或自然语言语义检索…"
              data-testid="rag-search-input"
            />
            <button class="btn btn-primary btn-sm" type="submit" :disabled="searching">
              {{ searching ? '检索中…' : '检索' }}
            </button>
          </form>
          <div v-if="searchMode" class="search-meta">
            当前检索模式：{{
              searchMode === 'FTS_ONLY' ? '仅全文降级（FTS5）' : '混合检索（向量 + 全文 RRF）'
            }}
          </div>
          <div class="hit-list">
            <article v-for="hit in searchHits" :key="`${hit.fileId}-${hit.index}`" class="hit-card">
              <header>
                <strong>[{{ hit.index }}] {{ hit.relativePath || hit.fileName }}</strong>
                <div class="hit-actions">
                  <span>相关度 {{ hit.score }}</span>
                  <button
                    class="btn btn-ghost btn-sm"
                    type="button"
                    @click="
                      openPreview(hit.kbId, hit.fileId, hit.fileName, hit.relativePath, hit.pageNo)
                    "
                  >
                    预览原文
                  </button>
                </div>
              </header>
              <p>{{ hit.snippet }}</p>
            </article>
          </div>
        </div>

        <!-- 3. 文档与权限 -->
        <div v-else-if="selectedKb" class="docs-panel">
          <div class="docs-head">
            <div>
              <h3>{{ selectedKb.name }}</h3>
              <p>
                {{
                  selectedKb.description || '默认只读预览，支持成员发起编辑申请或由所有者主动授权。'
                }}
              </p>
            </div>
            <div class="docs-actions">
              <button
                v-if="canWriteSelectedKb"
                class="btn btn-ghost btn-sm"
                type="button"
                data-testid="kb-new-doc-btn"
                @click="creatingDoc = true"
              >
                <BaseIcon name="file-plus" :size="14" /> 新建文档
              </button>
              <button
                v-if="canWriteSelectedKb"
                class="btn btn-primary btn-sm"
                type="button"
                data-testid="kb-upload-doc-btn"
                @click="triggerKbUpload"
              >
                <BaseIcon name="upload" :size="14" />
                {{
                  uploadingSelectedKbCount > 0
                    ? `上传入库中 (${uploadingSelectedKbCount})…`
                    : `上传到${selectedKb.spaceType === 'PERSONAL' ? '个人' : '团队'}知识库`
                }}
              </button>
              <button
                v-if="canWriteSelectedKb"
                class="btn btn-ghost btn-sm"
                type="button"
                @click="triggerReindex(null)"
              >
                <BaseIcon name="refresh" :size="14" /> 全部重索引
              </button>
              <button
                v-if="isAdminSelectedKb && selectedKb.spaceType === 'TEAM'"
                class="btn btn-danger btn-sm"
                type="button"
                @click="removeSelectedKb"
              >
                删除知识库
              </button>
            </div>
          </div>

          <section
            v-if="selectedKbTasks.length"
            class="kb-upload-queue"
            data-testid="kb-upload-queue"
          >
            <div class="kb-queue-head">
              <span>本知识库上传任务（{{ selectedKbTasks.length }}）</span>
              <button
                v-if="hasFinishedSelectedKbTasks"
                class="btn btn-ghost btn-sm"
                type="button"
                @click="clearFinishedSelectedKbTasks"
              >
                清除已结束
              </button>
            </div>
            <div class="kb-queue-list">
              <TaskCard v-for="task in selectedKbTasks" :key="task.id" :task="task" />
            </div>
          </section>

          <div v-if="isAdminSelectedKb" class="auto-folder-box">
            <label>
              <span>自动同步目录前缀（每行一个，本人上传/同步到这些目录的文件自动入库）</span>
              <textarea v-model="autoFoldersInput" rows="2" placeholder="如：docs/wiki"></textarea>
            </label>
            <button
              class="btn btn-ghost btn-sm"
              type="button"
              :disabled="savingKbMeta"
              @click="saveAutoFolders"
            >
              保存目录规则
            </button>
          </div>

          <div v-if="loadingFiles" class="state">正在加载文档列表…</div>
          <div v-else-if="!kbFiles.length" class="state">
            暂无绑定文档，可点击上方「上传到{{
              selectedKb.spaceType === 'PERSONAL' ? '个人' : '团队'
            }}知识库」直接上传，或在「文件工作台」中点击「加入知识库」。
          </div>
          <table v-else class="kb-table">
            <thead>
              <tr>
                <th>文件</th>
                <th>所有者</th>
                <th>索引状态</th>
                <th>切片</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="f in kbFiles" :key="f.fileId">
                <td>
                  <strong>{{ f.fileName }}</strong>
                  <div class="sub-path">{{ f.relativePath || '根目录' }}</div>
                </td>
                <td>{{ f.ownerUsername }}</td>
                <td>
                  <span class="idx-pill" :class="f.indexStatus.toLowerCase()">
                    {{ STATUS_LABELS[f.indexStatus] || f.indexStatus }}
                  </span>
                  <div v-if="f.errorMessage" class="err-hint">{{ f.errorMessage }}</div>
                </td>
                <td>{{ f.chunkCount }}</td>
                <td>
                  <div class="row-btns">
                    <button
                      class="btn btn-ghost btn-sm"
                      type="button"
                      @click="
                        openPreview(f.kbId, f.fileId, f.fileName, f.relativePath, null, f.fileSize)
                      "
                    >
                      预览
                    </button>
                    <button
                      v-if="f.canEdit && f.textEditable"
                      class="btn btn-ghost btn-sm"
                      type="button"
                      data-testid="kb-edit-text-btn"
                      @click="editorTarget = f"
                    >
                      在线编辑
                    </button>
                    <button
                      v-if="f.canEdit"
                      class="btn btn-ghost btn-sm"
                      type="button"
                      data-testid="kb-overwrite-btn"
                      @click="triggerOverwrite(f)"
                    >
                      覆盖上传
                    </button>
                    <button
                      v-if="!f.canEdit && !f.hasPendingEditRequest"
                      class="btn btn-ghost btn-sm"
                      type="button"
                      data-testid="kb-request-edit-btn"
                      @click="requestingFile = f"
                    >
                      申请编辑
                    </button>
                    <span v-else-if="!f.canEdit && f.hasPendingEditRequest" class="pending-tag">
                      申请待审批
                    </span>
                    <button
                      v-if="f.ownerId === auth.user?.id && selectedKb.spaceType === 'TEAM'"
                      class="btn btn-ghost btn-sm"
                      type="button"
                      data-testid="kb-manage-grants-btn"
                      @click="openGrantModal(f)"
                    >
                      编辑授权
                    </button>
                    <button
                      v-if="canWriteSelectedKb"
                      class="btn btn-ghost btn-sm"
                      type="button"
                      @click="triggerReindex(f.fileId)"
                    >
                      重索引
                    </button>
                    <button
                      v-if="canWriteSelectedKb"
                      class="btn btn-danger btn-sm"
                      type="button"
                      @click="unbindFile(f.fileId)"
                    >
                      移除
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>

          <div v-if="selectedKb.spaceType === 'TEAM'" class="members-box">
            <h4>团队成员</h4>
            <form v-if="isAdminSelectedKb" class="member-form" @submit.prevent="addOrUpdateMember">
              <input v-model="memberUsername" type="text" placeholder="输入用户名" required />
              <select v-model="memberRole">
                <option value="VIEWER">VIEWER（只读问答）</option>
                <option value="EDITOR">EDITOR（可增删绑定）</option>
                <option value="ADMIN">ADMIN（管理员）</option>
              </select>
              <button class="btn btn-primary btn-sm" type="submit">添加/更新</button>
            </form>
            <ul class="member-list">
              <li v-for="m in kbMembers" :key="m.userId">
                <span
                  >{{ m.username }} · <strong>{{ m.role }}</strong></span
                >
                <button
                  v-if="isAdminSelectedKb && m.userId !== auth.user?.id"
                  class="btn btn-ghost btn-sm"
                  type="button"
                  @click="removeMember(m.userId)"
                >
                  移除
                </button>
              </li>
            </ul>
          </div>
        </div>
      </section>
    </div>

    <input ref="overwriteInput" type="file" hidden @change="onOverwriteSelected" />
    <input
      ref="kbUploadInput"
      type="file"
      multiple
      hidden
      :accept="kbUploadAccept || undefined"
      data-testid="kb-upload-doc-input"
      @change="onKbUploadPicked"
    />

    <ChatConfigDialog
      v-if="showChatConfig && canConfigureChat"
      @close="showChatConfig = false"
      @saved="onChatConfigSaved"
    />

    <!-- 申请编辑理由弹窗 -->
    <div v-if="requestingFile" class="panel-backdrop" @click.self="requestingFile = null">
      <section class="panel-dialog small-dialog" role="dialog" aria-modal="true">
        <header class="panel-head">
          <h2>申请编辑权限：{{ requestingFile.fileName }}</h2>
          <button class="icon-btn" type="button" @click="requestingFile = null">
            <BaseIcon name="x" :size="16" />
          </button>
        </header>
        <div class="dialog-pad">
          <textarea
            v-model="requestReason"
            rows="3"
            placeholder="请填写申请原因（将发送给文件所有者审批）"
          ></textarea>
          <div class="dialog-btns">
            <button class="btn btn-ghost btn-sm" type="button" @click="requestingFile = null">
              取消
            </button>
            <button class="btn btn-primary btn-sm" type="button" @click="submitEditRequest">
              提交申请
            </button>
          </div>
        </div>
      </section>
    </div>

    <!-- 文件所有者主动授权/撤销弹窗 -->
    <div v-if="grantModalFile" class="panel-backdrop" @click.self="grantModalFile = null">
      <section class="panel-dialog small-dialog" role="dialog" aria-modal="true">
        <header class="panel-head">
          <h2>编辑权限管理：{{ grantModalFile.fileName }}</h2>
          <button class="icon-btn" type="button" @click="grantModalFile = null">
            <BaseIcon name="x" :size="16" />
          </button>
        </header>
        <div class="dialog-pad">
          <form class="member-form" @submit.prevent="submitProactiveGrant">
            <input v-model="grantTargetUser" type="text" placeholder="团队成员用户名" required />
            <input v-model="grantReason" type="text" placeholder="授权说明（可选）" />
            <button class="btn btn-primary btn-sm" type="submit">主动授权</button>
          </form>
          <ul class="grant-list">
            <li v-for="g in fileGrants" :key="g.id">
              <span>
                {{ g.granteeUsername }} · {{ g.status }}
                <small v-if="g.reason">({{ g.reason }})</small>
              </span>
              <button
                v-if="g.status === 'APPROVED'"
                class="btn btn-danger btn-sm"
                type="button"
                @click="handleRevokeGrant(g.id)"
              >
                撤销
              </button>
            </li>
          </ul>
        </div>
      </section>
    </div>

    <!-- 所有者待审批队列弹窗 -->
    <div v-if="showPendingModal" class="panel-backdrop" @click.self="showPendingModal = false">
      <section class="panel-dialog small-dialog" role="dialog" aria-modal="true">
        <header class="panel-head">
          <h2>待我审批的文档编辑申请</h2>
          <button class="icon-btn" type="button" @click="showPendingModal = false">
            <BaseIcon name="x" :size="16" />
          </button>
        </header>
        <div class="dialog-pad">
          <div v-if="!pendingGrants.length" class="state">暂无待审批申请</div>
          <ul v-else class="grant-list">
            <li v-for="g in pendingGrants" :key="g.id">
              <div>
                <strong>{{ g.granteeUsername }}</strong> 申请编辑
                <strong>{{ g.fileName }}</strong>（{{ g.kbName }}）
                <div class="sub-path">{{ g.reason || '无备注' }}</div>
              </div>
              <div class="row-btns">
                <button
                  class="btn btn-primary btn-sm"
                  type="button"
                  @click="handleDecideGrant(g.id, true)"
                >
                  批准
                </button>
                <button
                  class="btn btn-ghost btn-sm"
                  type="button"
                  @click="handleDecideGrant(g.id, false)"
                >
                  拒绝
                </button>
              </div>
            </li>
          </ul>
        </div>
      </section>
    </div>

    <FilePreviewDialog
      v-if="previewTarget"
      :kb-id="previewTarget.kbId"
      :file="previewTarget.file"
      :direct-url="previewTarget.directUrl"
      :initial-page="previewTarget.pageNo"
      :editable="Boolean(previewEditableFile)"
      @edit="openEditorFromPreview"
      @close="previewTarget = null"
      @download="downloadPreviewTarget"
    />

    <FileTextEditorDialog
      v-if="(editorTarget || creatingDoc) && selectedKb"
      :mode="creatingDoc ? 'create' : 'edit'"
      :kb-id="selectedKb.kbId"
      :kb-name="selectedKb.name"
      :file="creatingDoc ? null : editorTarget"
      @close="
        () => {
          editorTarget = null
          creatingDoc = false
        }
      "
      @saved="onKbEditorSaved"
    />
  </div>
</template>

<style scoped>
.kb-workspace {
  display: grid;
  gap: 14px;
}
.kb-offline-banner,
.kb-online-banner {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  padding: 10px 14px;
  border-radius: 12px;
  border: 1px solid var(--border);
  background: var(--surface-alt, rgba(255, 255, 255, 0.04));
  font-size: 13px;
}
.kb-offline-banner {
  border-color: rgba(245, 158, 11, 0.45);
}
.config-hint {
  color: var(--warn);
}
.private-badge {
  display: inline-flex;
  gap: 5px;
  align-items: center;
  color: var(--ok);
}
.dot-ok {
  width: 8px;
  height: 8px;
  border-radius: 999px;
  background: #22c55e;
}
.kb-layout {
  display: grid;
  grid-template-columns: 270px 1fr;
  gap: 16px;
  align-items: start;
}
.kb-sidebar,
.kb-main {
  border: 1px solid var(--border);
  border-radius: 16px;
  background: var(--surface);
  padding: 14px;
}
.sidebar-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 12px;
}
.sidebar-head h3 {
  margin: 0;
  font-size: 15px;
}
.create-kb-form {
  display: grid;
  gap: 8px;
  margin-bottom: 12px;
  padding: 10px;
  border-radius: 10px;
  border: 1px solid var(--border);
}
.create-kb-form input,
.create-kb-form select,
.search-bar input,
.member-form input,
.member-form select,
.auto-folder-box textarea,
.chat-composer textarea,
.dialog-pad textarea {
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--bg, transparent);
  color: var(--text);
  font-size: 13px;
}
.form-row,
.row-btns,
.hit-actions {
  display: flex;
  gap: 6px;
  align-items: center;
  flex-wrap: wrap;
}
.kb-list {
  list-style: none;
  padding: 0;
  margin: 0;
  display: grid;
  gap: 6px;
}
.kb-item {
  width: 100%;
  text-align: left;
  padding: 10px;
  border-radius: 10px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text);
  cursor: pointer;
}
.kb-item.active {
  border-color: var(--accent, #6366f1);
  background: rgba(99, 102, 241, 0.12);
}
.kb-item-title {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 6px;
}
.kb-badge,
.mode-tag,
.pending-tag {
  font-size: 11px;
  padding: 2px 7px;
  border-radius: 999px;
  border: 1px solid var(--border);
}
.kb-tabs {
  display: flex;
  gap: 8px;
  border-bottom: 1px solid var(--border);
  padding-bottom: 10px;
  margin-bottom: 12px;
}
.tab-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 7px 12px;
  border-radius: 9px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text);
  cursor: pointer;
  font-size: 13px;
}
.tab-btn.active {
  background: rgba(99, 102, 241, 0.14);
  border-color: var(--accent, #6366f1);
}
.chat-panel {
  display: grid;
  gap: 12px;
}
.chat-toolbar {
  display: grid;
  gap: 8px;
}
.session-strip,
.scope-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
}
.session-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 9px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: transparent;
  color: var(--text);
  font-size: 12px;
  cursor: pointer;
}
.session-chip.active {
  border-color: var(--accent, #6366f1);
}
.del-x {
  opacity: 0.7;
}
.check-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  padding: 3px 8px;
  border-radius: 8px;
  border: 1px solid var(--border);
}
.chat-messages {
  min-height: 280px;
  max-height: 480px;
  overflow-y: auto;
  display: grid;
  gap: 10px;
  padding: 8px 4px;
}
.chat-empty {
  text-align: center;
  padding: 48px 16px;
  opacity: 0.7;
  font-size: 13px;
}
.chat-msg {
  padding: 10px 12px;
  border-radius: 12px;
  border: 1px solid var(--border);
}
.chat-msg.user {
  background: rgba(99, 102, 241, 0.08);
}
.msg-role {
  font-size: 12px;
  font-weight: 600;
  margin-bottom: 6px;
  display: flex;
  gap: 8px;
  align-items: center;
}
.citations-wrap {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 8px;
}
.citation-pill {
  padding: 4px 9px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: transparent;
  color: var(--text);
  font-size: 12px;
  cursor: pointer;
}
.chat-composer,
.search-bar {
  display: flex;
  gap: 8px;
  align-items: flex-end;
}
.chat-composer textarea,
.search-bar input {
  flex: 1;
}
.hit-list {
  display: grid;
  gap: 10px;
  margin-top: 12px;
}
.hit-card {
  border: 1px solid var(--border);
  border-radius: 10px;
  padding: 10px 12px;
}
.hit-card header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 6px;
  font-size: 13px;
}
.hit-card p {
  margin: 0;
  font-size: 13px;
  white-space: pre-wrap;
}
.docs-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  margin-bottom: 12px;
}
.docs-head h3,
.docs-head p {
  margin: 0;
}
.docs-head p {
  font-size: 12px;
  opacity: 0.75;
  margin-top: 4px;
}
.kb-upload-queue {
  display: grid;
  gap: 8px;
  margin-bottom: 14px;
}
.kb-queue-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12px;
  font-weight: 600;
  opacity: 0.85;
}
.kb-queue-list {
  display: grid;
  gap: 8px;
}
.auto-folder-box {
  display: flex;
  gap: 10px;
  align-items: flex-end;
  margin-bottom: 14px;
}
.auto-folder-box label {
  flex: 1;
  display: grid;
  gap: 4px;
  font-size: 12px;
}
.kb-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
}
.kb-table th,
.kb-table td {
  padding: 10px 8px;
  border-bottom: 1px solid var(--border);
  text-align: left;
  vertical-align: middle;
}
.kb-table th,
.kb-table td:nth-child(2),
.kb-table td:nth-child(4) {
  white-space: nowrap;
}
.sub-path,
.err-hint {
  font-size: 11px;
  opacity: 0.75;
  margin-top: 3px;
}
.idx-pill {
  display: inline-block;
  padding: 2px 7px;
  border-radius: 999px;
  font-size: 11px;
  border: 1px solid var(--border);
  white-space: nowrap;
}
.members-box {
  margin-top: 18px;
  padding-top: 14px;
  border-top: 1px solid var(--border);
}
.member-form {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
.member-list,
.grant-list {
  list-style: none;
  padding: 0;
  margin: 0;
  display: grid;
  gap: 6px;
}
.member-list li,
.grant-list li {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 6px 10px;
  border: 1px solid var(--border);
  border-radius: 8px;
  font-size: 13px;
}
.small-dialog {
  width: min(520px, 94vw);
}
.dialog-pad {
  padding: 14px 20px 18px;
  display: grid;
  gap: 12px;
}
.dialog-btns {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
@media (max-width: 860px) {
  .kb-layout {
    grid-template-columns: 1fr;
  }
}
</style>
