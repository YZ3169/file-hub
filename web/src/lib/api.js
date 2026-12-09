import { clearSession, getToken } from './auth'

export class ApiError extends Error {
  constructor(code, message, status = 0, retryAfterMs = 0) {
    super(message)
    this.name = 'ApiError'
    this.code = code
    this.status = status
    // setTimeout 超过有符号 32 位整数会溢出成近乎立即重试。
    this.retryAfterMs = Number.isFinite(retryAfterMs)
      ? Math.min(Math.max(0, retryAfterMs), 2_147_483_647)
      : 0
  }

  /** 哪些错误值得重试：网络/5xx/超时/分片校验失败/存储瞬时失败 */
  get retriable() {
    if (this.status >= 500 || this.status === 429) return true
    return [-1, 50001, 30004, 30005, 20003, 50000].includes(this.code)
  }
}

const DEFAULT_TIMEOUT = 30_000
const UPLOAD_TIMEOUT = 120_000
const MERGE_TIMEOUT = 600_000

function parseRetryAfter(value) {
  const text = value?.trim()
  if (!text) return 0
  if (/^\d+$/.test(text)) return Number(text) * 1000
  // HTTP 日期包含月份名称；不要把负数、小数等无效秒数当作日期。
  return /[a-z]/i.test(text) ? Date.parse(text) - Date.now() : 0
}

/**
 * 把「用户主动取消」和「超时」两个 signal 合到一起。
 *
 * 取消（暂停/删除任务）必须让 fetch 立刻中断；超时则要变成一个可重试的 ApiError。
 * 支持 AbortSignal.any 的浏览器直接用组合信号，不支持时手工转发。
 */
function combineSignals(external, timeoutMs) {
  const signals = []
  let timer = null
  let timeoutController = null

  if (external) signals.push(external)

  if (typeof AbortSignal !== 'undefined' && typeof AbortSignal.timeout === 'function') {
    signals.push(AbortSignal.timeout(timeoutMs))
  } else {
    timeoutController = new AbortController()
    timer = setTimeout(() => {
      timeoutController.abort(new DOMException('请求超时', 'TimeoutError'))
    }, timeoutMs)
    signals.push(timeoutController.signal)
  }

  let signal
  if (signals.length === 1) {
    signal = signals[0]
  } else if (typeof AbortSignal.any === 'function') {
    signal = AbortSignal.any(signals)
  } else {
    const controller = new AbortController()
    for (const s of signals) {
      if (s.aborted) {
        controller.abort(s.reason)
        break
      }
      s.addEventListener('abort', () => controller.abort(s.reason), { once: true })
    }
    signal = controller.signal
  }

  return {
    signal,
    cleanup: () => {
      if (timer) clearTimeout(timer)
    },
  }
}

async function request(path, options = {}) {
  const {
    signal: externalSignal,
    timeout = DEFAULT_TIMEOUT,
    auth: withAuth = true,
    ...rest
  } = options
  const combined = combineSignals(externalSignal, timeout)

  const headers = new Headers(rest.headers || {})
  const requestToken = withAuth ? getToken() : null
  if (requestToken) headers.set('Authorization', `Bearer ${requestToken}`)

  let res
  try {
    res = await fetch(path, { ...rest, headers, signal: combined.signal })
    const retryAfterMs = parseRetryAfter(res.headers?.get('Retry-After'))
    const text = await res.text()
    let body = null
    if (text) {
      try {
        body = JSON.parse(text)
      } catch {
        throw new ApiError(
          50000,
          `服务端返回了非 JSON 响应（HTTP ${res.status}）`,
          res.status,
          retryAfterMs,
        )
      }
    }

    if (!res.ok) {
      // 401 代表会话失效；清空本地会话并通知 App 回登录页。
      // 登录/注册接口用 auth:false，密码错误不会被误判成「登录过期」。
      // 账号切换后，旧请求迟到的 401 不能撤销新会话。
      if (res.status === 401 && withAuth && getToken() === requestToken) {
        clearSession()
      }
      throw new ApiError(
        body?.code ?? res.status,
        body?.msg ?? `请求失败（HTTP ${res.status}）`,
        res.status,
        retryAfterMs,
      )
    }
    if (!body || body.code === undefined) {
      throw new ApiError(50000, '服务端返回格式异常', res.status)
    }
    if (body.code !== 0) {
      throw new ApiError(body.code, body.msg || '请求失败', res.status)
    }
    return body.data
  } catch (e) {
    // 用户主动暂停/取消：原样抛出，调用方靠 AbortError 识别
    if (e.name === 'AbortError') {
      if (externalSignal?.aborted) throw e
      throw new ApiError(50001, `请求超时（${Math.round(timeout / 1000)} 秒）`, 0)
    }
    if (e.name === 'TimeoutError') {
      throw new ApiError(50001, `请求超时（${Math.round(timeout / 1000)} 秒）`, 0)
    }
    if (e instanceof ApiError) throw e
    throw new ApiError(-1, '无法连接服务端：请确认 file-hub 已启动', 0)
  } finally {
    combined.cleanup()
  }
}

// ---- 认证 ----

export const register = (username, password) =>
  request('/api/auth/register', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, password }),
    auth: false,
  })

export const login = (username, password) =>
  request('/api/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, password }),
    auth: false,
  })

export const me = () => request('/api/auth/me')

export const logout = () => request('/api/auth/logout', { method: 'POST' })

export const changePassword = (currentPassword, newPassword) =>
  request('/api/auth/password', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ currentPassword, newPassword }),
  })

// ---- 文件 ----

export const getConfig = () => request('/api/file/config')

export const checkInstant = (hash, size) =>
  request(`/api/file/check?hash=${encodeURIComponent(hash)}&size=${size}`)

export const initUpload = (payload, signal) =>
  request('/api/file/init', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
    signal,
  })

export const uploadChunk = ({ fileId, index, blob, chunkHash, signal }) => {
  const fd = new FormData()
  fd.append('fileId', fileId)
  fd.append('index', String(index))
  if (chunkHash) fd.append('chunkHash', chunkHash)
  fd.append('chunk', blob)
  return request('/api/file/chunk', {
    method: 'POST',
    body: fd,
    signal,
    timeout: UPLOAD_TIMEOUT,
  })
}

export const completeUpload = (fileId, signal) =>
  request(`/api/file/${fileId}/complete`, {
    method: 'POST',
    signal,
    timeout: MERGE_TIMEOUT,
  })

export const getStatus = (fileId, signal) =>
  request(`/api/file/${fileId}/status`, { timeout: 60_000, signal })

/**
 * 分页文件列表。
 * @param {object} query page（从 1 开始）、size（1–100）、keyword、status（0/1/null）、sort
 */
export const listFiles = ({
  page = 1,
  size = 10,
  keyword = '',
  status = null,
  category = '',
  sort = 'time_desc',
  scope = null,
  signal,
} = {}) => {
  const qs = new URLSearchParams({ page: String(page), size: String(size), sort })
  if (keyword) qs.set('keyword', keyword)
  if (status !== null && status !== undefined && status !== '') qs.set('status', String(status))
  if (category) qs.set('category', category)
  if (scope) qs.set('scope', scope)
  return request(`/api/file/list?${qs.toString()}`, { signal })
}

export const getStats = (scope = null) =>
  request(`/api/file/stats${scope ? `?scope=${encodeURIComponent(scope)}` : ''}`)

export const deleteFile = (fileId) =>
  request(`/api/file/${encodeURIComponent(fileId)}`, { method: 'DELETE', timeout: 60_000 })

export const trashFile = (fileId) =>
  request(`/api/file/${encodeURIComponent(fileId)}/trash`, { method: 'POST', timeout: 60_000 })

export const restoreFile = (fileId) =>
  request(`/api/file/${encodeURIComponent(fileId)}/restore`, { method: 'POST', timeout: 60_000 })

export const listTrash = ({ page = 1, size = 20 } = {}) =>
  request(`/api/file/trash?page=${page}&size=${size}`)

export const emptyTrash = () => request('/api/file/trash', { method: 'DELETE', timeout: 60_000 })

// ---- 目录树与批量操作 ----

export const getFolderTree = ({
  dir = '',
  keyword = '',
  category = '',
  sort = 'time_desc',
  scope = null,
  signal,
} = {}) => {
  const qs = new URLSearchParams({ dir, sort })
  if (keyword) qs.set('keyword', keyword)
  if (category) qs.set('category', category)
  if (scope) qs.set('scope', scope)
  return request(`/api/file/tree?${qs.toString()}`, { signal })
}

export const createFolder = (path) =>
  request('/api/file/folder', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ path }),
  })

export const moveFile = (fileId, targetDir, newName = null) =>
  request(`/api/file/${encodeURIComponent(fileId)}/move`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ targetDir, ...(newName ? { newName } : {}) }),
  })

export const moveFolder = (sourcePath, targetPath) =>
  request('/api/file/folder/move', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ sourcePath, targetPath }),
  })

export const trashFolder = (folderPath) =>
  request('/api/file/folder/trash', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ folderPath }),
  })

export const batchMove = (fileIds, targetDir) =>
  request('/api/file/batch/move', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ fileIds, targetDir }),
  })

export const batchTrash = (fileIds) =>
  request('/api/file/batch/trash', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ fileIds }),
  })

export const batchRestore = (fileIds) =>
  request('/api/file/batch/restore', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ fileIds }),
  })

export const batchDelete = (fileIds) =>
  request('/api/file/batch/delete', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ fileIds }),
  })

export const createZipTicket = ({ fileIds = null, folderPath = null } = {}) =>
  request('/api/file/zip-ticket', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      ...(fileIds ? { fileIds } : {}),
      ...(folderPath !== null ? { folderPath } : {}),
    }),
  })

/**
 * 浏览器下载票据。Bearer Token 无法附加到 <a href>，先换一张 5 分钟的
 * 短期票据，再把返回的 url 交给浏览器。
 */
export const createDownloadTicket = (fileId) =>
  request(`/api/file/${encodeURIComponent(fileId)}/download-ticket`)

export const createFileText = ({ fileName, dir = '', content = '', overwrite = false }) =>
  request('/api/file/text', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ fileName, dir, content, overwrite: Boolean(overwrite) }),
  })

export const saveFileText = (fileId, content, expectedFileHash = null) =>
  request(`/api/file/${encodeURIComponent(fileId)}/text`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      content,
      ...(expectedFileHash ? { expectedFileHash } : {}),
    }),
  })

/** 抓取文本预览切片（最多 2MB，避免大日志文件把浏览器内存撑爆） */
export async function fetchTextPreview(url, maxBytes = 2 * 1024 * 1024, options = {}) {
  const { auth: withAuth = false, signal = undefined, fileSize = null } = options
  const headers = {}
  if (fileSize !== 0 && maxBytes > 0) {
    headers.Range = `bytes=0-${maxBytes - 1}`
  }
  const requestToken = withAuth ? getToken() : null
  if (requestToken) {
    headers.Authorization = `Bearer ${requestToken}`
  }
  const fetchOptions = { headers }
  if (signal) fetchOptions.signal = signal
  const res = await fetch(url, fetchOptions)
  const rawEtag = (res.headers?.get('ETag') || '').trim()
  const etag = rawEtag
    .replace(/^W\//i, '')
    .replace(/^"(.*)"$/, '$1')
    .trim()
  if (res.status === 416) {
    const contentRange = (res.headers?.get('Content-Range') || '').trim()
    if (/^bytes\s+\*\/0$/i.test(contentRange)) {
      return { text: '', truncated: false, totalSize: 0, ...(etag ? { etag } : {}) }
    }
  }
  if (!res.ok && res.status !== 206) {
    if (res.status === 401 && withAuth && requestToken && getToken() === requestToken) {
      clearSession()
    }
    let detail = ''
    try {
      const raw = await res.text()
      const parsed = JSON.parse(raw)
      if (parsed && typeof parsed === 'object') {
        detail = parsed.msg || parsed.message || ''
      }
    } catch {
      detail = ''
    }
    throw new Error(detail || `加载预览内容失败（HTTP ${res.status}）`)
  }
  const contentRange = res.headers?.get('Content-Range') || ''
  const totalMatch = /\/(\d+)$/.exec(contentRange)
  const partialRange = /^bytes 0-(\d+)\/(\d+)$/i.exec(contentRange)
  let truncated = res.status === 206 && totalMatch !== null && Number(totalMatch[1]) > maxBytes
  if (options.forEditing && res.status === 206) {
    // 只允许把能确认覆盖完整文件的 Range 响应用于保存。
    truncated ||= !partialRange || Number(partialRange[1]) + 1 !== Number(partialRange[2])
  }
  let text
  if (options.forEditing && !truncated) {
    const bytes = await res.arrayBuffer()
    truncated =
      bytes.byteLength > maxBytes ||
      (partialRange !== null && bytes.byteLength !== Number(partialRange[2]))
    try {
      // 保留 UTF-8 BOM，使编辑保存后仍能按原编码识别文件。
      text = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes)
    } catch {
      throw new Error('在线编辑仅支持 UTF-8 文本，请使用原编码编辑后覆盖上传')
    }
    if (text.includes('\0')) {
      throw new Error('文件包含空字节，无法按 UTF-8 文本在线编辑')
    }
  } else {
    text = await res.text()
  }
  const contentType = (res.headers?.get('Content-Type') || '').toLowerCase()
  const disposition = res.headers?.get('Content-Disposition') || ''
  if (res.status === 200 && !disposition && contentType.includes('application/json')) {
    let parsed
    try {
      parsed = JSON.parse(text)
    } catch {
      parsed = null
    }
    if (
      parsed &&
      typeof parsed === 'object' &&
      typeof parsed.code === 'number' &&
      parsed.code !== 0 &&
      (typeof parsed.msg === 'string' || typeof parsed.message === 'string')
    ) {
      throw new Error(parsed.msg || parsed.message || '加载预览内容失败')
    }
  }
  const totalSize = totalMatch ? Number(totalMatch[1]) : text.length
  return {
    text,
    truncated: truncated || (res.status === 206 && totalSize > maxBytes),
    totalSize,
    ...(etag ? { etag } : {}),
  }
}

// ---- 提取码分享（管理端，需登录）----

export const createShare = (fileId, expiresInDays = 7, options = {}) =>
  request('/api/share', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      fileId,
      expiresInDays,
      ...(options.requireCode !== undefined ? { requireCode: options.requireCode } : {}),
      ...(options.maxDownloads !== undefined && options.maxDownloads !== null
        ? { maxDownloads: options.maxDownloads }
        : {}),
    }),
  })

export const saveShareToMySpace = (token, { code = null, ticket = null } = {}) =>
  request(`/api/share/${encodeURIComponent(token)}/save`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ ...(code ? { code } : {}), ...(ticket ? { ticket } : {}) }),
  })

export const listShares = ({ page = 1, size = 20 } = {}) =>
  request(`/api/share/mine?page=${page}&size=${size}`)

export const cancelShare = (token) =>
  request(`/api/share/${encodeURIComponent(token)}`, { method: 'DELETE' })

export const resetShareCode = (token) =>
  request(`/api/share/${encodeURIComponent(token)}/reset-code`, { method: 'POST' })

// ---- 提取码分享（匿名，绝不带 Authorization）----
// 默认匿名访问；受保护的分享由调用方显式附带当前会话。

export const getPublicConfig = () => request('/api/file/config', { auth: false })

export const getPublicShareMeta = (token, { auth = false } = {}) =>
  request(`/api/public/share/${encodeURIComponent(token)}`, { auth })

export const verifyShareCode = (token, code, { auth = false } = {}) =>
  request(`/api/public/share/${encodeURIComponent(token)}/verify`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code }),
    auth,
  })

// ---- 管理员：完整性检查 ----

/**
 * 扫描已完成文件。deep=true 会复算每个文件的 SHA-256，大库里可能要跑很久，
 * 因此单独给一个长超时；浅扫描只 stat，几百条通常秒回。
 */
export const scanIntegrity = ({ deep = false, limit = 100 } = {}) =>
  request(`/api/admin/integrity/scan?deep=${deep}&limit=${limit}`, {
    timeout: deep ? 600_000 : 60_000,
  })

export const repairIntegrity = (fileIds) =>
  request('/api/admin/integrity/repair', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ fileIds }),
    timeout: 600_000,
  })

// ---- 审计日志 & 管理员用户配额 ----

export const listAuditLogs = ({ page = 1, size = 20, action = '', scope = '' } = {}) => {
  const qs = new URLSearchParams({ page: String(page), size: String(size) })
  if (action) qs.set('action', action)
  if (scope) qs.set('scope', scope)
  return request(`/api/audit/logs?${qs.toString()}`)
}

export const listAdminUsers = ({ page = 1, size = 20 } = {}) =>
  request(`/api/admin/users?page=${page}&size=${size}`)

export const updateUserQuota = (userId, quotaBytes) =>
  request(`/api/admin/users/${encodeURIComponent(userId)}/quota`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ quotaBytes }),
  })

export const updateUserStatus = (userId, enabled) =>
  request(`/api/admin/users/${encodeURIComponent(userId)}/status`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ enabled }),
  })

// ---- 桌面端本地目录同步 ----

export const listDesktopSync = () => request('/api/desktop/sync')

export const pickDesktopSyncFolder = () =>
  request('/api/desktop/sync/pick', {
    method: 'POST',
    timeout: 300_000,
  })

export const addDesktopSync = (grantId, targetDir) =>
  request('/api/desktop/sync', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ grantId, targetDir }),
  })

export const toggleDesktopSync = (id, enabled, grantId = null) =>
  request(`/api/desktop/sync/${encodeURIComponent(id)}/toggle`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(grantId ? { enabled, grantId } : { enabled }),
  })

export const authorizeDesktopSync = (id, grantId) =>
  request(`/api/desktop/sync/${encodeURIComponent(id)}/authorize`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ grantId }),
  })

export const runDesktopSync = (id) =>
  request(`/api/desktop/sync/${encodeURIComponent(id)}/run`, { method: 'POST', timeout: 600_000 })

export const deleteDesktopSync = (id) =>
  request(`/api/desktop/sync/${encodeURIComponent(id)}`, { method: 'DELETE' })

// ---- RAG 知识库与问答 ----

export const listKbs = () => request('/api/kb')

export const createKb = ({ name, description = '', spaceType = 'TEAM', autoFolders = [] }) =>
  request('/api/kb', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ name, description, spaceType, autoFolders }),
  })

export const updateKb = (kbId, payload) =>
  request(`/api/kb/${encodeURIComponent(kbId)}`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  })

export const deleteKb = (kbId) =>
  request(`/api/kb/${encodeURIComponent(kbId)}`, { method: 'DELETE' })

export const listKbMembers = (kbId) => request(`/api/kb/${encodeURIComponent(kbId)}/members`)

export const upsertKbMember = (kbId, username, role) =>
  request(`/api/kb/${encodeURIComponent(kbId)}/members`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, role }),
  })

export const removeKbMember = (kbId, userId) =>
  request(`/api/kb/${encodeURIComponent(kbId)}/members/${encodeURIComponent(userId)}`, {
    method: 'DELETE',
  })

export const listKbFiles = (kbId) => request(`/api/kb/${encodeURIComponent(kbId)}/files`)

export const bindKbFiles = (
  kbId,
  { fileIds = null, folderPath = null, signal: bodySignal } = {},
  { signal } = {},
) =>
  request(`/api/kb/${encodeURIComponent(kbId)}/files`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      ...(fileIds ? { fileIds } : {}),
      ...(folderPath ? { folderPath } : {}),
    }),
    signal: signal ?? bodySignal,
  })

export const unbindKbFile = (kbId, fileId) =>
  request(`/api/kb/${encodeURIComponent(kbId)}/files/${encodeURIComponent(fileId)}`, {
    method: 'DELETE',
  })

export const reindexKb = (kbId, fileId = null) => {
  const qs = fileId ? `?fileId=${encodeURIComponent(fileId)}` : ''
  return request(`/api/kb/${encodeURIComponent(kbId)}/reindex${qs}`, { method: 'POST' })
}

export const createKbPreviewTicket = (kbId, fileId) =>
  request(`/api/kb/${encodeURIComponent(kbId)}/files/${encodeURIComponent(fileId)}/download-ticket`)

export const requestKbEdit = (kbId, fileId, reason = '', expiresAt = null) =>
  request(`/api/kb/${encodeURIComponent(kbId)}/files/${encodeURIComponent(fileId)}/edit-requests`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ reason, ...(expiresAt ? { expiresAt } : {}) }),
  })

export const grantKbEdit = (kbId, fileId, username, reason = '', expiresAt = null) =>
  request(`/api/kb/${encodeURIComponent(kbId)}/files/${encodeURIComponent(fileId)}/edit-grants`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, reason, ...(expiresAt ? { expiresAt } : {}) }),
  })

export const listKbFileGrants = (kbId, fileId) =>
  request(`/api/kb/${encodeURIComponent(kbId)}/files/${encodeURIComponent(fileId)}/edit-grants`)

export const listPendingEditGrants = () => request('/api/kb/edit-grants/pending')

export const getPendingEditGrantCount = () => request('/api/kb/edit-grants/pending-count')

export const decideEditGrant = (grantId, approve) =>
  request(`/api/kb/edit-grants/${encodeURIComponent(grantId)}/decide`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ approve }),
  })

export const revokeEditGrant = (grantId) =>
  request(`/api/kb/edit-grants/${encodeURIComponent(grantId)}`, { method: 'DELETE' })

export const uploadKbFileContent = (kbId, fileId, file, expectedFileHash = null) => {
  const qs = expectedFileHash ? `?expectedFileHash=${encodeURIComponent(expectedFileHash)}` : ''
  return request(
    `/api/kb/${encodeURIComponent(kbId)}/files/${encodeURIComponent(fileId)}/content${qs}`,
    {
      method: 'PUT',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: file,
      timeout: 300_000,
    },
  )
}

export const saveKbFileText = (kbId, fileId, content, expectedFileHash = null) =>
  request(`/api/kb/${encodeURIComponent(kbId)}/files/${encodeURIComponent(fileId)}/text`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      content,
      ...(expectedFileHash ? { expectedFileHash } : {}),
    }),
  })

export const createKbFileText = (kbId, { fileName, dir = '', content = '', overwrite = false }) =>
  request(`/api/kb/${encodeURIComponent(kbId)}/files/text`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ fileName, dir, content, overwrite: Boolean(overwrite) }),
  })

export const getRagHealth = () => request('/api/rag/health', { timeout: 5_000 })

const chatConfigPath = '/api/admin/rag/chat-config'
export const getChatConfig = () => request(chatConfigPath)
export const testModelConnection = (config) =>
  request(`${chatConfigPath}/test`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(config),
  })
export const saveChatConfig = (config) =>
  request(chatConfigPath, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(config),
  })
export const resetChatConfig = () => request(chatConfigPath, { method: 'DELETE' })

export const searchRag = ({ query, kbIds = [], topK = 6 }) =>
  request('/api/rag/search', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ query, kbIds, topK }),
  })

export const listRagSessions = () => request('/api/rag/sessions')

export const createRagSession = ({ title = '新对话', kbIds = [], strictMode = true } = {}) =>
  request('/api/rag/sessions', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ title, kbIds, strictMode }),
  })

export const deleteRagSession = (sessionId) =>
  request(`/api/rag/sessions/${encodeURIComponent(sessionId)}`, { method: 'DELETE' })

export const listRagMessages = (sessionId) =>
  request(`/api/rag/sessions/${encodeURIComponent(sessionId)}/messages`)

/**
 * 流式问答（SSE）：携带 Bearer Token 调用 /api/rag/chat/stream 并解析事件帧。
 */
export async function streamRagChat(
  { sessionId = null, query, kbIds = [], strictMode = true, topK = 6 },
  { signal, onEvent } = {},
) {
  const token = getToken()
  const headers = {
    'Content-Type': 'application/json',
    Accept: 'text/event-stream',
  }
  if (token) headers.Authorization = `Bearer ${token}`

  const res = await fetch('/api/rag/chat/stream', {
    method: 'POST',
    headers,
    body: JSON.stringify({ sessionId, query, kbIds, strictMode, topK }),
    signal,
  })

  if (!res.ok) {
    if (res.status === 401 && getToken() === token) {
      clearSession()
    }
    let msg = `问答请求失败（HTTP ${res.status}）`
    try {
      const json = await res.json()
      if (json?.msg) msg = json.msg
    } catch {
      // ignore non-json
    }
    throw new ApiError(res.status, msg, res.status)
  }

  const contentType = (res.headers?.get('content-type') || '').toLowerCase()
  if (contentType.includes('application/json')) {
    const json = await res.json().catch(() => null)
    if (json && typeof json.code === 'number' && json.code !== 0) {
      throw new ApiError(json.code, json.msg || '问答请求失败', res.status)
    }
  }

  const reader = res.body?.getReader()
  if (!reader) return

  const decoder = new TextDecoder('utf-8')
  let buffer = ''

  const processFrame = (frameText) => {
    const lines = frameText.split(/\r?\n/)
    let eventName = 'message'
    const dataLines = []
    for (const line of lines) {
      if (!line || line.startsWith(':')) continue
      if (line.startsWith('event:')) {
        eventName = line.slice('event:'.length).trim()
      } else if (line.startsWith('data:')) {
        const raw = line.slice('data:'.length)
        dataLines.push(raw.startsWith(' ') ? raw.slice(1) : raw)
      }
    }
    if (!dataLines.length) return
    const rawData = dataLines.join('\n')
    let parsed = rawData
    try {
      parsed = JSON.parse(rawData)
    } catch {
      // keep raw string
    }
    onEvent?.(eventName, parsed)
  }

  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      const parts = buffer.split(/\r?\n\r?\n/)
      buffer = parts.pop() || ''
      for (const part of parts) {
        if (part.trim()) processFrame(part)
      }
    }
    buffer += decoder.decode()
    for (const part of buffer.split(/\r?\n\r?\n/)) {
      if (part.trim()) processFrame(part)
    }
  } catch (err) {
    reader.cancel?.().catch(() => {})
    throw err
  } finally {
    reader.releaseLock?.()
  }
}
