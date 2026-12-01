<script setup>
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import BaseIcon from './BaseIcon.vue'
import AppIcon from './AppIcon.vue'
import { listKbs } from '../lib/api'
import { addFiles, state, toast } from '../stores/uploader'
import { auth } from '../lib/auth'
import { formatBytes } from '../lib/format'
import { collectDroppedFiles } from '../lib/uploadFiles'

const input = ref(null)
const folderInput = ref(null)
const dragging = ref(false)
const reading = ref(0)
const kbs = ref([])
const selectedKbId = ref('')
let dragDepth = 0
let selectionEpoch = 0

const writableKbs = computed(() =>
  kbs.value.filter((kb) => kb.myRole === 'ADMIN' || kb.myRole === 'EDITOR'),
)
const personalKbs = computed(() => writableKbs.value.filter((kb) => kb.spaceType === 'PERSONAL'))
const teamKbs = computed(() => writableKbs.value.filter((kb) => kb.spaceType !== 'PERSONAL'))
const selectedKb = computed(
  () => writableKbs.value.find((kb) => kb.kbId === selectedKbId.value) || null,
)

async function loadWritableKbs() {
  const epoch = selectionEpoch
  if (!auth.token || !state.config?.ragEnabled) {
    kbs.value = []
    selectedKbId.value = ''
    return
  }
  try {
    const list = await listKbs()
    if (epoch !== selectionEpoch) return
    kbs.value = Array.isArray(list) ? list : []
    if (selectedKbId.value && !writableKbs.value.some((kb) => kb.kbId === selectedKbId.value)) {
      selectedKbId.value = ''
    }
  } catch {
    // 知识库列表获取失败不阻塞正常文件上传
  }
}

function enqueueFiles(files) {
  if (selectedKb.value) {
    addFiles(files, {
      targetKbId: selectedKb.value.kbId,
      targetKbName: selectedKb.value.name,
    })
  } else {
    addFiles(files)
  }
}

function onPaste(event) {
  if (!auth.token) return
  const target = event.target
  if (
    target &&
    (['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName) || target.isContentEditable)
  ) {
    return
  }
  const rawFiles = Array.from(event.clipboardData?.files || [])
  if (!rawFiles.length) return
  event.preventDefault()
  const stamp = new Date().toISOString().replace(/[-:T]/g, '').slice(0, 15)
  const normalized = rawFiles.map((f, idx) => {
    if (f.name === 'image.png' && f.type === 'image/png') {
      const suffix = rawFiles.length > 1 ? `-${idx + 1}` : ''
      return new File([f], `screenshot-${stamp}${suffix}.png`, {
        type: f.type,
        lastModified: f.lastModified,
      })
    }
    return f
  })
  enqueueFiles(normalized)
  toast(`已从剪贴板加入 ${normalized.length} 个文件`, 'info')
}

watch(
  () => auth.token,
  () => {
    selectionEpoch++
    selectedKbId.value = ''
    loadWritableKbs()
  },
  { flush: 'sync' },
)
watch(
  () => state.config?.ragEnabled,
  () => loadWritableKbs(),
)
onMounted(() => {
  window.addEventListener('paste', onPaste)
  loadWritableKbs()
})
onUnmounted(() => {
  selectionEpoch++
  window.removeEventListener('paste', onPaste)
})

function pick() {
  input.value?.click()
}

function pickFolder() {
  if (!('webkitdirectory' in folderInput.value)) {
    toast('当前浏览器不支持选择文件夹，请使用新版 Chrome 或 Edge，或尝试拖入文件夹', 'warn')
    return
  }
  folderInput.value?.click()
}

function onChange(event) {
  if (event.target.files?.length) enqueueFiles(event.target.files)
  else if (event.target === folderInput.value) toast('文件夹为空，没有可上传的文件', 'warn')
  event.target.value = ''
}

function onDragEnter() {
  dragDepth += 1
  dragging.value = true
}

function onDragLeave() {
  dragDepth -= 1
  if (dragDepth <= 0) {
    dragDepth = 0
    dragging.value = false
  }
}

async function onDrop(event) {
  dragDepth = 0
  dragging.value = false
  const transfer = event.dataTransfer
  if (
    !transfer?.files?.length &&
    !Array.from(transfer?.items || []).some((item) => item.kind === 'file')
  )
    return
  const epoch = selectionEpoch
  reading.value++
  try {
    const files = await collectDroppedFiles(transfer)
    if (epoch !== selectionEpoch) return
    if (files.length) enqueueFiles(files)
    else toast('文件夹为空，没有可上传的文件', 'warn')
  } catch (error) {
    if (epoch === selectionEpoch) toast(`${error.message}；本次拖入的文件未加入队列`, 'error')
  } finally {
    reading.value--
  }
}
</script>

<template>
  <section
    class="dropzone"
    :class="{ dragging }"
    @click="pick"
    @dragenter.prevent="onDragEnter"
    @dragover.prevent
    @dragleave.prevent="onDragLeave"
    @drop.prevent="onDrop"
  >
    <input ref="input" type="file" multiple hidden @click.stop @change="onChange" />
    <input
      ref="folderInput"
      type="file"
      webkitdirectory
      multiple
      hidden
      @click.stop
      @change="onChange"
    />

    <div class="drop-glow" aria-hidden="true"></div>
    <div class="drop-icon" aria-hidden="true">
      <AppIcon :size="76" />
    </div>

    <div class="drop-copy">
      <h2>{{ dragging ? '松开即可加入队列' : '拖拽文件或文件夹到这里' }}</h2>
      <p>大文件自动切片 · 断网/刷新后只补缺失分片 · 相同内容 0 字节秒传</p>
      <p class="folder-hint" aria-live="polite">
        {{
          reading
            ? '正在读取文件夹内容…'
            : '支持 Ctrl+V 粘贴文件或截图 · 文件夹会递归上传并保留相对路径'
        }}
      </p>
    </div>

    <div class="drop-meta">
      <span class="pill">
        <BaseIcon name="layers" :size="14" />
        分片 {{ formatBytes(state.config.chunkSize) }}
      </span>
      <span class="pill">
        <BaseIcon name="shield" :size="14" />
        逐片 + 整文件 SHA-256
      </span>
      <span class="pill">
        <BaseIcon name="server" :size="14" />
        {{ state.config.backend || '本地存储' }}
      </span>
      <label
        v-if="state.config?.ragEnabled && writableKbs.length"
        class="pill kb-target-pill"
        @click.stop
      >
        <BaseIcon name="spark" :size="14" />
        <span>自动入库</span>
        <select v-model="selectedKbId" class="kb-target-select" data-testid="upload-kb-select">
          <option value="">不自动加入知识库</option>
          <optgroup v-if="personalKbs.length" label="个人知识库">
            <option v-for="kb in personalKbs" :key="kb.kbId" :value="kb.kbId">
              {{ kb.name }}（个人）
            </option>
          </optgroup>
          <optgroup v-if="teamKbs.length" label="团队知识库">
            <option v-for="kb in teamKbs" :key="kb.kbId" :value="kb.kbId">
              {{ kb.name }}（团队）
            </option>
          </optgroup>
        </select>
      </label>
    </div>

    <div class="drop-actions">
      <button class="btn btn-primary drop-btn" type="button" @click.stop="pick">
        <BaseIcon name="upload" :size="16" />
        选择文件
      </button>
      <button class="btn drop-btn" type="button" @click.stop="pickFolder">
        <BaseIcon name="folder" :size="16" />
        选择文件夹
      </button>
    </div>
  </section>
</template>

<style scoped>
.dropzone {
  position: relative;
  display: grid;
  grid-template-columns: auto 1fr auto;
  grid-template-areas:
    'icon copy button'
    'meta meta meta';
  align-items: center;
  gap: 18px 20px;
  padding: 26px 28px 22px;
  border: 1px dashed var(--border-strong);
  border-radius: var(--radius-lg);
  background:
    linear-gradient(
      135deg,
      rgba(109, 93, 252, 0.09),
      rgba(34, 211, 238, 0.035) 45%,
      transparent 70%
    ),
    var(--panel);
  box-shadow: var(--shadow-soft);
  cursor: pointer;
  transition:
    border-color 0.2s ease,
    transform 0.2s ease,
    background 0.2s ease;
  overflow: hidden;
}

.dropzone:hover,
.dropzone:focus-visible {
  border-color: rgba(109, 93, 252, 0.65);
  transform: translateY(-1px);
  outline: none;
}

.dropzone.dragging {
  border-color: var(--brand-2);
  background:
    linear-gradient(135deg, rgba(34, 211, 238, 0.16), rgba(109, 93, 252, 0.12) 60%, transparent),
    var(--panel);
  box-shadow:
    0 0 0 4px rgba(34, 211, 238, 0.12),
    var(--shadow-soft);
}

.drop-glow {
  position: absolute;
  width: 280px;
  height: 280px;
  right: -90px;
  top: -150px;
  border-radius: 50%;
  background: radial-gradient(circle, rgba(109, 93, 252, 0.36), transparent 65%);
  filter: blur(10px);
  pointer-events: none;
}

.drop-icon {
  grid-area: icon;
  display: grid;
  place-items: center;
  width: 76px;
  height: 76px;
  filter: drop-shadow(0 8px 12px rgba(8, 15, 30, 0.18));
  transition: transform 0.2s ease;
}

.dropzone:hover .drop-icon,
.dropzone.dragging .drop-icon {
  transform: translateY(-2px);
}

@media (prefers-reduced-motion: reduce) {
  .dropzone,
  .drop-icon {
    transition: none;
  }

  .dropzone:hover,
  .dropzone:hover .drop-icon,
  .dropzone.dragging .drop-icon {
    transform: none;
  }
}

.drop-copy {
  grid-area: copy;
  min-width: 0;
}

.drop-copy h2 {
  margin: 0 0 6px;
  font-size: clamp(18px, 2vw, 22px);
  font-weight: 650;
  letter-spacing: -0.01em;
}

.drop-copy p {
  margin: 0;
  color: var(--muted);
  font-size: 13.5px;
  line-height: 1.6;
}

.drop-actions {
  grid-area: button;
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}

.drop-btn {
  white-space: nowrap;
}

.drop-copy .folder-hint {
  margin-top: 4px;
  font-size: 12px;
}

.drop-meta {
  grid-area: meta;
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  padding-top: 4px;
}

.drop-meta .pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 10px;
  border: 1px solid var(--border);
  border-radius: 999px;
  background: var(--panel-2);
  color: var(--muted);
  font-size: 12px;
}

.drop-meta .kb-target-pill {
  cursor: default;
}

.kb-target-select {
  border: none;
  background: transparent;
  color: var(--text);
  font-size: 12px;
  outline: none;
  cursor: pointer;
}

@media (max-width: 760px) {
  .dropzone {
    grid-template-columns: auto 1fr;
    grid-template-areas:
      'icon copy'
      'meta meta'
      'button button';
    padding: 22px;
  }

  .drop-btn {
    flex: 1;
    justify-content: center;
  }
}
</style>
