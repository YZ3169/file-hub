<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import BaseIcon from './BaseIcon.vue'
import MarkdownContent from './MarkdownContent.vue'
import {
  createDownloadTicket,
  createFileText,
  createKbFileText,
  createKbPreviewTicket,
  fetchTextPreview,
  saveFileText,
  saveKbFileText,
} from '../lib/api'
import { getToken } from '../lib/auth'
import { formatBytes } from '../lib/format'
import {
  applyExtensionToName,
  DEFAULT_MAX_TEXT_EDIT_BYTES,
  extensionOf,
  isMarkdownFile,
  isTextEditableFile,
  QUICK_DOC_EXTENSIONS,
  resolveCreateFileName,
} from '../lib/textFiles'
import { toast } from '../stores/uploader'

const props = defineProps({
  mode: { type: String, default: 'edit' },
  kbId: { type: String, default: '' },
  kbName: { type: String, default: '' },
  file: { type: Object, default: null },
  initialDir: { type: String, default: '' },
  maxBytes: { type: Number, default: DEFAULT_MAX_TEXT_EDIT_BYTES },
  allowedExtensions: { type: Array, default: null },
})

const emit = defineEmits(['close', 'saved'])

const isCreate = computed(() => props.mode === 'create')
const isKbMode = computed(() => Boolean(props.kbId))

const loading = ref(!isCreate.value)
const loaded = ref(isCreate.value)
const saving = ref(false)
const truncated = ref(false)
const conflict = ref(false)
const duplicateConflict = ref(false)
const error = ref('')
const content = ref('')
const initialContent = ref('')
const loadedFileHash = ref('')
const fileNameInput = ref('')
const selectedExt = ref('md')
const dirInput = ref(props.initialDir || '')
const editorPane = ref('edit')
const fileNameEl = ref(null)
const textareaEl = ref(null)

let loadController = null
let unmounted = false

const resolvedFileName = computed(() =>
  isCreate.value
    ? resolveCreateFileName(fileNameInput.value, selectedExt.value)
    : props.file?.fileName || '',
)

const isMarkdown = computed(() => {
  const name = resolvedFileName.value
  if (name) return isMarkdownFile(name)
  return isCreate.value && (selectedExt.value === 'md' || selectedExt.value === 'markdown')
})

const byteLength = computed(() => new TextEncoder().encode(content.value).length)
const charCount = computed(() => content.value.length)
const lineCount = computed(() => (content.value ? content.value.split(/\r\n|\r|\n/).length : 0))
const overSizeLimit = computed(() => byteLength.value > props.maxBytes)

const isDirty = computed(() => {
  if (!loaded.value) return false
  if (isCreate.value) {
    return content.value !== '' || fileNameInput.value.trim() !== ''
  }
  return content.value !== initialContent.value
})

const canSave = computed(() => {
  if (!loaded.value || loading.value || saving.value || truncated.value) return false
  if (isCreate.value) return Boolean(fileNameInput.value.trim())
  return true
})

const dialogTitle = computed(() => {
  if (isCreate.value) {
    return isKbMode.value
      ? `新建知识库文档${props.kbName ? `：${props.kbName}` : ''}`
      : '在线新建文档'
  }
  return `在线编辑：${props.file?.fileName || ''}`
})

const dialogSubtitle = computed(() => {
  if (isCreate.value) {
    return isKbMode.value
      ? '保存后将直接存入你的文件库、自动绑定到当前知识库并触发索引'
      : '编辑完成后直接保存到目标目录，无需本地中转上传'
  }
  return isKbMode.value
    ? '保存后将原地更新原文件版本并自动触发重新索引'
    : '保存后将原地更新文件版本；若已加入知识库也会自动触发重索引'
})

const saveButtonLabel = computed(() => {
  if (saving.value) return '正在保存…'
  if (isCreate.value) {
    return isKbMode.value ? '保存并入库' : '保存并上传'
  }
  return isKbMode.value ? '保存并重索引' : '保存修改'
})

watch(fileNameInput, (val) => {
  duplicateConflict.value = false
  const ext = extensionOf(val)
  if (ext && QUICK_DOC_EXTENSIONS.some((item) => item.ext === ext)) {
    selectedExt.value = ext
  }
})

watch(dirInput, () => {
  duplicateConflict.value = false
})

watch(isMarkdown, (md) => {
  if (!md) {
    editorPane.value = 'edit'
  }
})

function pickQuickExt(ext) {
  selectedExt.value = ext
  duplicateConflict.value = false
  if (fileNameInput.value.trim()) {
    fileNameInput.value = applyExtensionToName(fileNameInput.value, ext)
  }
}

function requestClose() {
  if (saving.value) return
  if (isDirty.value && !window.confirm('当前有未保存的修改，确定放弃并关闭吗？')) {
    return
  }
  emit('close')
}

function onWindowKeyDown(event) {
  if (event.key === 'Escape') {
    event.preventDefault()
    requestClose()
    return
  }
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 's') {
    event.preventDefault()
    if (canSave.value) {
      save()
    }
  }
}

function onTextareaTab(event) {
  const el = event.target
  if (!el || typeof el.selectionStart !== 'number') return
  const start = el.selectionStart
  const end = el.selectionEnd
  content.value = `${content.value.slice(0, start)}  ${content.value.slice(end)}`
  nextTick(() => {
    el.selectionStart = start + 2
    el.selectionEnd = start + 2
  })
}

async function load() {
  if (isCreate.value || !props.file?.fileId) return
  loadController?.abort()
  const controller = new AbortController()
  loadController = controller
  loading.value = true
  loaded.value = false
  truncated.value = false
  conflict.value = false
  error.value = ''
  try {
    const token = getToken()
    let res
    if (isKbMode.value) {
      if (token) {
        const url = `/api/kb/${encodeURIComponent(props.kbId)}/files/${encodeURIComponent(props.file.fileId)}/content?inline=true`
        res = await fetchTextPreview(url, props.maxBytes, {
          auth: true,
          forEditing: true,
          signal: controller.signal,
          fileSize: props.file?.fileSize,
        })
      } else {
        const ticket = await createKbPreviewTicket(props.kbId, props.file.fileId)
        if (unmounted || controller.signal.aborted) return
        res = await fetchTextPreview(ticket.url, props.maxBytes, {
          forEditing: true,
          signal: controller.signal,
          fileSize: props.file?.fileSize,
        })
      }
    } else if (token) {
      const url = `/api/file/${encodeURIComponent(props.file.fileId)}/download?inline=true`
      res = await fetchTextPreview(url, props.maxBytes, {
        auth: true,
        forEditing: true,
        signal: controller.signal,
        fileSize: props.file?.fileSize,
      })
    } else {
      const ticket = await createDownloadTicket(props.file.fileId)
      if (unmounted || controller.signal.aborted) return
      res = await fetchTextPreview(`${ticket.url}&inline=true`, props.maxBytes, {
        forEditing: true,
        signal: controller.signal,
        fileSize: props.file?.fileSize,
      })
    }
    if (unmounted || controller.signal.aborted) return
    content.value = res.text
    initialContent.value = res.text
    loadedFileHash.value = res.etag || props.file?.fileHash || ''
    truncated.value = Boolean(res.truncated)
    loaded.value = true
    if (
      isMarkdown.value &&
      !truncated.value &&
      typeof window !== 'undefined' &&
      window.innerWidth > 760
    ) {
      editorPane.value = 'split'
    }
  } catch (e) {
    if (unmounted || controller.signal.aborted || e?.name === 'AbortError') return
    error.value = e.message || '读取文件内容失败'
  } finally {
    if (!unmounted && loadController === controller) {
      loading.value = false
    }
  }
}

async function save(forceOverwrite = false) {
  if (!canSave.value) {
    return
  }
  if (byteLength.value > props.maxBytes) {
    const limitMb = Math.round((props.maxBytes / (1024 * 1024)) * 10) / 10
    error.value = `内容大小超过在线编辑上限（${limitMb} MB），请精简内容或改用「覆盖上传」`
    return
  }

  if (isCreate.value) {
    const finalName = resolvedFileName.value
    if (!finalName) {
      error.value = '请输入文件名'
      return
    }
    if (!isTextEditableFile(finalName, props.allowedExtensions)) {
      error.value = '暂不支持在线新建该格式，请使用文本、Markdown 或代码类扩展名'
      return
    }
    if (isKbMode.value && byteLength.value === 0) {
      error.value = '空文档不参与知识库索引，请先输入内容再保存'
      return
    }

    saving.value = true
    duplicateConflict.value = false
    error.value = ''
    try {
      const payload = {
        fileName: finalName,
        dir: dirInput.value.trim(),
        content: content.value,
        overwrite: Boolean(forceOverwrite),
      }
      const created = isKbMode.value
        ? await createKbFileText(props.kbId, payload)
        : await createFileText(payload)
      if (unmounted) return
      initialContent.value = content.value
      fileNameInput.value = ''
      toast(
        isKbMode.value ? '已新建文档并触发知识库索引' : `文档「${finalName}」已保存并上传`,
        'success',
      )
      emit('saved', created)
      emit('close')
    } catch (e) {
      if (unmounted) return
      if (e?.code === 10009) {
        duplicateConflict.value = true
        error.value = e.message || '当前目录已存在同名文件，可修改文件名或确认覆盖'
      } else {
        error.value = e.message || '保存失败'
      }
    } finally {
      if (!unmounted) {
        saving.value = false
      }
    }
    return
  }

  saving.value = true
  conflict.value = false
  error.value = ''
  try {
    const expectedHash = loadedFileHash.value || props.file?.fileHash || ''
    let updated
    if (isKbMode.value) {
      updated = expectedHash
        ? await saveKbFileText(props.kbId, props.file.fileId, content.value, expectedHash)
        : await saveKbFileText(props.kbId, props.file.fileId, content.value)
    } else {
      updated = expectedHash
        ? await saveFileText(props.file.fileId, content.value, expectedHash)
        : await saveFileText(props.file.fileId, content.value)
    }
    if (unmounted) return
    initialContent.value = content.value
    toast(isKbMode.value ? '已保存并触发知识库重新索引' : '已保存修改', 'success')
    emit('saved', updated)
    emit('close')
  } catch (e) {
    if (unmounted) return
    if (e?.code === 43013) {
      conflict.value = true
      error.value = e.message || '文件已被他人修改，已保留您的草稿，请先复制草稿或重新加载最新版本'
    } else {
      error.value = e.message || '保存失败'
    }
  } finally {
    if (!unmounted) {
      saving.value = false
    }
  }
}

function reloadAfterConflict() {
  if (loading.value || saving.value) return
  if (isDirty.value && !window.confirm('重新加载最新版本将覆盖当前未保存的草稿，确定继续吗？')) {
    return
  }
  load()
}

onMounted(() => {
  window.addEventListener('keydown', onWindowKeyDown)
  if (isCreate.value) {
    if (typeof window !== 'undefined' && window.innerWidth > 760 && isMarkdown.value) {
      editorPane.value = 'split'
    }
    nextTick(() => fileNameEl.value?.focus())
  } else {
    load()
  }
})

onBeforeUnmount(() => {
  unmounted = true
  loadController?.abort()
  loadController = null
  window.removeEventListener('keydown', onWindowKeyDown)
})
</script>

<template>
  <div class="panel-backdrop" @click.self="requestClose">
    <section
      class="panel-dialog text-editor-dialog"
      :class="{ wide: isMarkdown && editorPane === 'split' }"
      role="dialog"
      aria-modal="true"
      aria-labelledby="kb-editor-title"
      data-testid="kb-text-editor-dialog"
    >
      <header class="panel-head">
        <div>
          <h2 id="kb-editor-title">
            <BaseIcon :name="isCreate ? 'file-plus' : 'edit'" :size="18" /> {{ dialogTitle }}
          </h2>
          <span>{{ dialogSubtitle }}</span>
        </div>
        <div class="head-controls">
          <div
            v-if="isMarkdown && loaded && !truncated"
            class="mode-switch"
            role="group"
            aria-label="编辑与预览视图"
          >
            <button
              class="btn btn-sm"
              :class="editorPane === 'edit' ? 'btn-primary' : 'btn-ghost'"
              type="button"
              data-testid="editor-mode-edit"
              @click="editorPane = 'edit'"
            >
              编辑
            </button>
            <button
              class="btn btn-sm split-btn"
              :class="editorPane === 'split' ? 'btn-primary' : 'btn-ghost'"
              type="button"
              data-testid="editor-mode-split"
              @click="editorPane = 'split'"
            >
              <BaseIcon name="columns" :size="13" /> 分屏
            </button>
            <button
              class="btn btn-sm"
              :class="editorPane === 'preview' ? 'btn-primary' : 'btn-ghost'"
              type="button"
              data-testid="editor-mode-preview"
              @click="editorPane = 'preview'"
            >
              预览
            </button>
          </div>
          <button
            class="icon-btn"
            type="button"
            aria-label="关闭编辑器"
            :disabled="saving"
            @click="requestClose"
          >
            <BaseIcon name="x" :size="16" />
          </button>
        </div>
      </header>

      <div v-if="isCreate" class="create-meta" data-testid="text-editor-create-meta">
        <div class="meta-row">
          <label class="meta-field meta-name">
            <span>文件名</span>
            <input
              ref="fileNameEl"
              v-model="fileNameInput"
              type="text"
              placeholder="如：会议纪要 或 notes.md（不填后缀自动补齐）"
              :disabled="saving"
              data-testid="text-editor-filename"
            />
          </label>
          <label class="meta-field meta-dir">
            <span>保存目录（可选）</span>
            <input
              v-model="dirInput"
              type="text"
              placeholder="根目录留空，如 docs/2026"
              :disabled="saving"
              data-testid="text-editor-dir"
            />
          </label>
        </div>
        <div class="ext-bar">
          <span class="ext-label">快捷格式</span>
          <button
            v-for="item in QUICK_DOC_EXTENSIONS"
            :key="item.ext"
            class="ext-chip"
            :class="{ active: selectedExt === item.ext }"
            type="button"
            :disabled="saving"
            :data-testid="`ext-chip-${item.ext}`"
            @click="pickQuickExt(item.ext)"
          >
            {{ item.label }}
          </button>
          <span v-if="resolvedFileName" class="resolved-hint">
            将保存为：<code>{{
              dirInput.trim() ? `${dirInput.trim()}/${resolvedFileName}` : resolvedFileName
            }}</code>
          </span>
        </div>
      </div>

      <div v-if="error" class="state error" role="alert">
        <span>{{ error }}</span>
        <button
          v-if="conflict"
          class="btn btn-ghost btn-sm conflict-reload-btn"
          type="button"
          :disabled="loading || saving"
          data-testid="kb-text-editor-reload"
          @click="reloadAfterConflict"
        >
          重新加载最新版本
        </button>
        <button
          v-if="duplicateConflict"
          class="btn btn-primary btn-sm conflict-reload-btn"
          type="button"
          :disabled="saving"
          data-testid="text-editor-overwrite"
          @click="save(true)"
        >
          覆盖同名文件
        </button>
      </div>

      <div v-if="loading" class="state">正在载入文件内容…</div>
      <div v-else-if="loaded" class="editor-body">
        <div v-if="truncated" class="warn-tip">
          文件超过 5MB，仅加载了前段内容，请改用「上传覆盖」避免截断原文件。
        </div>
        <div
          class="editor-workspace"
          :class="{
            'is-split': isMarkdown && editorPane === 'split' && !truncated,
            'is-preview': isMarkdown && editorPane === 'preview' && !truncated,
          }"
        >
          <textarea
            v-show="!isMarkdown || editorPane !== 'preview' || truncated"
            ref="textareaEl"
            v-model="content"
            class="editor-textarea"
            rows="18"
            :placeholder="isCreate ? '在这里输入文档内容（支持 Tab 缩进、Ctrl+S 快捷保存）…' : ''"
            :disabled="truncated || saving"
            data-testid="kb-text-editor-input"
            @keydown.tab.prevent="onTextareaTab"
          ></textarea>
          <div
            v-if="isMarkdown && editorPane !== 'edit' && !truncated"
            class="editor-preview-pane"
            data-testid="text-editor-md-preview"
          >
            <MarkdownContent
              :source="content"
              empty-text="实时 Markdown 预览：输入标题、列表、代码块或链接即可预览效果。"
              test-id="editor-markdown-preview"
            />
          </div>
        </div>
      </div>

      <footer class="dialog-actions">
        <div class="editor-status" data-testid="text-editor-stats">
          <span v-if="isDirty" class="dirty-dot">● 未保存</span>
          <span>{{ lineCount }} 行 · {{ charCount }} 字符</span>
          <span :class="{ 'size-over': overSizeLimit }">
            {{ formatBytes(byteLength) }} / {{ formatBytes(maxBytes) }}
          </span>
          <span class="shortcut-hint">Ctrl+S 保存</span>
        </div>
        <div class="action-buttons">
          <button
            class="btn btn-ghost btn-sm"
            type="button"
            :disabled="saving"
            @click="requestClose"
          >
            取消
          </button>
          <button
            class="btn btn-primary btn-sm"
            type="button"
            :disabled="!canSave"
            data-testid="kb-text-editor-save"
            @click="save(false)"
          >
            {{ saveButtonLabel }}
          </button>
        </div>
      </footer>
    </section>
  </div>
</template>

<style scoped>
.panel-backdrop {
  position: fixed;
  inset: 0;
  z-index: 60;
  display: grid;
  place-items: center;
  padding: 20px;
  background: rgba(5, 8, 18, 0.72);
  backdrop-filter: blur(8px);
}

.panel-dialog {
  display: flex;
  flex-direction: column;
  width: min(860px, 100%);
  max-height: 90vh;
  border: 1px solid var(--border-strong);
  border-radius: var(--radius-lg);
  background: var(--bg);
  box-shadow: 0 28px 80px rgba(0, 0, 0, 0.5);
  overflow: hidden;
}

.panel-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  padding: 16px 20px;
  border-bottom: 1px solid var(--border);
  background: var(--panel);
  flex-shrink: 0;
}

.panel-head h2 {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 0 0 2px;
  font-size: 17px;
}

.panel-head span {
  color: var(--muted);
  font-size: 12px;
}

.icon-btn {
  display: grid;
  place-items: center;
  width: 32px;
  height: 32px;
  border: 1px solid var(--border);
  border-radius: 9px;
  background: var(--panel-2);
  color: var(--muted);
  cursor: pointer;
}

.state {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding: 14px 20px;
  color: var(--muted);
  font-size: 13px;
}

.state.error {
  border-bottom: 1px solid color-mix(in srgb, var(--danger) 35%, transparent);
  background: color-mix(in srgb, var(--danger) 12%, transparent);
  color: var(--danger);
}

.text-editor-dialog {
  width: min(860px, 100%);
}

.text-editor-dialog.wide {
  width: min(1140px, 100%);
}

.head-controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.mode-switch {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.create-meta {
  padding: 12px 20px;
  border-bottom: 1px solid var(--border);
  background: color-mix(in srgb, var(--panel) 55%, transparent);
  display: grid;
  gap: 10px;
}

.meta-row {
  display: grid;
  grid-template-columns: minmax(0, 1.5fr) minmax(0, 1fr);
  gap: 10px;
}

.meta-field {
  display: grid;
  gap: 4px;
  font-size: 12px;
  color: var(--muted);
}

.meta-field input {
  width: 100%;
  padding: 7px 10px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--surface);
  color: var(--text);
  font-size: 13px;
}

.ext-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.ext-label {
  font-size: 12px;
  color: var(--muted);
  margin-right: 2px;
}

.ext-chip {
  padding: 3px 9px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: var(--surface);
  color: var(--muted);
  font-family: var(--mono);
  font-size: 12px;
  cursor: pointer;
}

.ext-chip.active {
  border-color: var(--brand);
  background: color-mix(in srgb, var(--brand) 16%, transparent);
  color: var(--text);
}

.resolved-hint {
  margin-left: auto;
  font-size: 12px;
  color: var(--muted);
}

.resolved-hint code {
  font-family: var(--mono);
  color: var(--text);
}

.editor-body {
  padding: 14px 20px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-height: 0;
  flex: 1;
  overflow-y: auto;
}

.warn-tip {
  padding: 8px 12px;
  border-radius: 8px;
  background: rgba(245, 158, 11, 0.14);
  color: #fbbf24;
  font-size: 13px;
}

.editor-workspace {
  display: grid;
  grid-template-columns: 1fr;
  gap: 12px;
  min-height: 320px;
  flex: 1;
}

.editor-workspace.is-split {
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
}

.editor-textarea {
  width: 100%;
  min-height: 320px;
  max-height: 52vh;
  padding: 12px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--surface);
  color: var(--text);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 13px;
  line-height: 1.55;
  resize: vertical;
  tab-size: 2;
}

.editor-preview-pane {
  min-height: 320px;
  max-height: 52vh;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--surface);
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.dialog-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  padding: 12px 20px 16px;
  border-top: 1px solid var(--border);
}

.editor-status {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  font-size: 12px;
  color: var(--muted);
  font-variant-numeric: tabular-nums;
}

.dirty-dot {
  color: var(--warn, #f59e0b);
  font-weight: 500;
}

.size-over {
  color: var(--danger, #ef4444);
  font-weight: 600;
}

.shortcut-hint {
  opacity: 0.78;
}

.action-buttons {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
  margin-left: auto;
}

.conflict-reload-btn {
  margin-left: 10px;
}

@media (max-width: 760px) {
  .panel-backdrop {
    padding: 10px;
  }

  .panel-dialog {
    max-height: 92vh;
  }

  .panel-head {
    flex-wrap: wrap;
    padding: 12px 14px;
    gap: 10px;
  }

  .create-meta,
  .editor-body {
    padding: 12px 14px;
  }

  .dialog-actions {
    padding: 10px 14px 12px;
  }

  .editor-workspace,
  .editor-textarea,
  .editor-preview-pane {
    min-height: 220px;
  }

  .meta-row {
    grid-template-columns: 1fr;
  }

  .split-btn {
    display: none;
  }

  .editor-workspace.is-split {
    grid-template-columns: 1fr;
  }

  .editor-workspace.is-split .editor-preview-pane {
    display: none;
  }

  .shortcut-hint {
    display: none;
  }
}
</style>
