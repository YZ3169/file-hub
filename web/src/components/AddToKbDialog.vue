<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import BaseIcon from './BaseIcon.vue'
import { bindKbFiles, listKbs } from '../lib/api'
import { toast } from '../stores/uploader'

const props = defineProps({
  fileIds: { type: Array, default: () => [] },
  folderPath: { type: String, default: '' },
  label: { type: String, default: '' },
})

const emit = defineEmits(['close', 'done'])

const kbs = ref([])
const selectedKbId = ref('')
const loading = ref(true)
const submitting = ref(false)
const error = ref('')

const writableKbs = computed(() =>
  kbs.value.filter((kb) => kb.myRole === 'ADMIN' || kb.myRole === 'EDITOR'),
)

async function load() {
  loading.value = true
  error.value = ''
  try {
    kbs.value = await listKbs()
    if (writableKbs.value.length > 0) {
      selectedKbId.value = writableKbs.value[0].kbId
    }
  } catch (e) {
    error.value = e.message || '加载知识库列表失败'
  } finally {
    loading.value = false
  }
}

async function submit() {
  if (!selectedKbId.value) return
  submitting.value = true
  error.value = ''
  try {
    const res = await bindKbFiles(selectedKbId.value, {
      fileIds: props.fileIds.length ? props.fileIds : null,
      folderPath: props.folderPath || null,
    })
    if (res.bound === 0 && res.skipped > 0) {
      error.value = '所选文件格式或大小不支持知识库索引（空文件、超限或非支持格式），未能加入知识库'
      toast(error.value, 'error')
      return
    }
    if (res.bound === 0) {
      error.value = '未找到可加入知识库的已完成文件'
      return
    }
    if (res.skipped > 0) {
      toast(
        `已加入 ${res.bound} 个支持索引的文件，另有 ${res.skipped} 个因格式或大小不支持未加入`,
        'warn',
      )
    } else {
      toast(`已加入知识库：入队 ${res.bound} 个文件`, 'success')
    }
    emit('done')
    emit('close')
  } catch (e) {
    error.value = e.message || '加入知识库失败'
  } finally {
    submitting.value = false
  }
}

function onWindowKeyDown(event) {
  if (event.key === 'Escape') {
    event.preventDefault()
    emit('close')
  }
}

onMounted(() => {
  window.addEventListener('keydown', onWindowKeyDown)
  load()
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onWindowKeyDown)
})
</script>

<template>
  <div class="panel-backdrop" @click.self="emit('close')">
    <section
      class="panel-dialog add-kb-dialog"
      role="dialog"
      aria-modal="true"
      aria-labelledby="add-kb-title"
      data-testid="add-to-kb-dialog"
    >
      <header class="panel-head">
        <div>
          <h2 id="add-kb-title"><BaseIcon name="spark" :size="18" /> 加入知识库</h2>
          <span>{{ label || `已选 ${fileIds.length} 个文件` }}</span>
        </div>
        <button class="icon-btn" type="button" aria-label="关闭" @click="emit('close')">
          <BaseIcon name="x" :size="16" />
        </button>
      </header>

      <div class="dialog-body">
        <div v-if="error" class="state error" role="alert">{{ error }}</div>
        <div v-else-if="loading" class="state">正在加载知识库…</div>
        <div v-else-if="!writableKbs.length" class="state">
          没有可写入的知识库（需要 ADMIN 或 EDITOR 角色）
        </div>
        <label v-else class="field">
          <span>目标知识库</span>
          <select v-model="selectedKbId" data-testid="add-to-kb-select">
            <option v-for="kb in writableKbs" :key="kb.kbId" :value="kb.kbId">
              {{ kb.name }} ({{ kb.spaceType === 'PERSONAL' ? '个人' : '团队' }})
            </option>
          </select>
        </label>
      </div>

      <footer class="dialog-actions">
        <button class="btn btn-ghost btn-sm" type="button" @click="emit('close')">取消</button>
        <button
          class="btn btn-primary btn-sm"
          type="button"
          :disabled="submitting || !selectedKbId"
          data-testid="add-to-kb-submit"
          @click="submit"
        >
          {{ submitting ? '正在加入…' : '确认加入' }}
        </button>
      </footer>
    </section>
  </div>
</template>

<style scoped>
.add-kb-dialog {
  width: min(460px, 94vw);
}
.dialog-body {
  padding: 16px 20px;
}
.field {
  display: grid;
  gap: 8px;
  font-size: 13px;
}
.field select {
  padding: 8px 10px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--surface);
  color: var(--text);
}
.dialog-actions {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
  padding: 12px 20px 16px;
  border-top: 1px solid var(--border);
}
</style>
