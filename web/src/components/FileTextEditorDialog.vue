<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import BaseIcon from './BaseIcon.vue'
import { createKbPreviewTicket, fetchTextPreview, saveKbFileText } from '../lib/api'
import { getToken } from '../lib/auth'
import { toast } from '../stores/uploader'

const props = defineProps({
  kbId: { type: String, required: true },
  file: { type: Object, required: true },
  maxBytes: { type: Number, default: 5 * 1024 * 1024 },
})

const emit = defineEmits(['close', 'saved'])

const loading = ref(true)
const loaded = ref(false)
const saving = ref(false)
const truncated = ref(false)
const conflict = ref(false)
const error = ref('')
const content = ref('')
const initialContent = ref('')
const loadedFileHash = ref('')
let loadController = null
let unmounted = false

const isDirty = computed(() => loaded.value && content.value !== initialContent.value)
const canSave = computed(() => loaded.value && !loading.value && !saving.value && !truncated.value)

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
  }
}

async function load() {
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
    if (unmounted || controller.signal.aborted) return
    content.value = res.text
    initialContent.value = res.text
    loadedFileHash.value = res.etag || props.file?.fileHash || ''
    truncated.value = Boolean(res.truncated)
    loaded.value = true
  } catch (e) {
    if (unmounted || controller.signal.aborted || e?.name === 'AbortError') return
    error.value = e.message || '读取文件内容失败'
  } finally {
    if (!unmounted && loadController === controller) {
      loading.value = false
    }
  }
}

async function save() {
  if (!canSave.value) {
    return
  }
  const byteLength = new TextEncoder().encode(content.value).length
  if (byteLength > props.maxBytes) {
    const limitMb = Math.round((props.maxBytes / (1024 * 1024)) * 10) / 10
    error.value = `内容大小超过在线编辑上限（${limitMb} MB），请精简内容或改用「覆盖上传」`
    return
  }
  saving.value = true
  conflict.value = false
  error.value = ''
  try {
    const expectedHash = loadedFileHash.value || props.file?.fileHash || ''
    if (expectedHash) {
      await saveKbFileText(props.kbId, props.file.fileId, content.value, expectedHash)
    } else {
      await saveKbFileText(props.kbId, props.file.fileId, content.value)
    }
    if (unmounted) return
    initialContent.value = content.value
    toast('已保存并触发知识库重新索引', 'success')
    emit('saved')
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
  load()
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
      role="dialog"
      aria-modal="true"
      aria-labelledby="kb-editor-title"
      data-testid="kb-text-editor-dialog"
    >
      <header class="panel-head">
        <div>
          <h2 id="kb-editor-title">
            <BaseIcon name="edit" :size="18" /> 在线编辑：{{ file.fileName }}
          </h2>
          <span>保存后将原地更新原文件版本并自动触发重新索引</span>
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
      </header>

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
      </div>
      <div v-if="loading" class="state">正在载入文件内容…</div>
      <div v-else-if="loaded" class="editor-body">
        <div v-if="truncated" class="warn-tip">
          文件超过 5MB，仅加载了前段内容，请改用「上传覆盖」避免截断原文件。
        </div>
        <textarea
          v-model="content"
          class="editor-textarea"
          rows="18"
          :disabled="truncated || saving"
          data-testid="kb-text-editor-input"
        ></textarea>
      </div>

      <footer class="dialog-actions">
        <button class="btn btn-ghost btn-sm" type="button" :disabled="saving" @click="requestClose">
          取消
        </button>
        <button
          class="btn btn-primary btn-sm"
          type="button"
          :disabled="!canSave"
          data-testid="kb-text-editor-save"
          @click="save"
        >
          {{ saving ? '正在保存…' : '保存并重索引' }}
        </button>
      </footer>
    </section>
  </div>
</template>

<style scoped>
.text-editor-dialog {
  width: min(820px, 95vw);
}
.editor-body {
  padding: 14px 20px;
  display: grid;
  gap: 10px;
}
.warn-tip {
  padding: 8px 12px;
  border-radius: 8px;
  background: rgba(245, 158, 11, 0.14);
  color: #fbbf24;
  font-size: 13px;
}
.editor-textarea {
  width: 100%;
  min-height: 360px;
  padding: 12px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--surface);
  color: var(--text);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 13px;
  line-height: 1.55;
  resize: vertical;
}
.dialog-actions {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
  padding: 12px 20px 16px;
  border-top: 1px solid var(--border);
}
.conflict-reload-btn {
  margin-left: 10px;
}
</style>
