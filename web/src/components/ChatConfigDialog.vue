<script setup>
import { computed, onMounted, ref } from 'vue'
import BaseIcon from './BaseIcon.vue'
import { getChatConfig, resetChatConfig, saveChatConfig, testModelConnection } from '../lib/api'

const emit = defineEmits(['close', 'saved'])
const types = {
  chat: {
    name: '对话',
    icon: 'spark',
    example: 'gpt-4o-mini',
    ollama: 'qwen3:8b',
    path: '/chat/completions',
    hint: '发送问题、最近对话和命中的文档片段，生成带引用的回答。',
  },
  embedding: {
    name: '向量',
    icon: 'layers',
    example: 'text-embedding-3-small',
    ollama: 'bge-m3',
    path: '/embeddings',
    hint: '发送文档切片和查询文本。更换服务或模型后自动补建向量，期间仍可全文检索。',
  },
  rerank: {
    name: '重排序',
    icon: 'sliders',
    example: 'bge-reranker-v2-m3',
    path: '/rerank',
    hint: '发送问题和候选文档片段，重新排列检索结果。支持云端或本地 /rerank 服务（如 SiliconFlow、Jina、Xinference、TEI）。',
  },
}
const dialog = ref(null)
const original = ref(null)
const active = ref('chat')
const drafts = ref({})
const cloudMemory = ref({})
const ollamaMemory = ref({})
const privateMode = ref(false)
const busy = ref('')
const error = ref('')
const tested = ref(false)
const current = computed(() => drafts.value[active.value])
const info = computed(() => types[active.value])
const endpoint = (kind) => (kind === 'chat' ? original.value : original.value?.[kind])
const normalizeBaseUrl = (kind, value) => {
  const cleaned = (value || '').trim().replace(/\/+$/, '')
  const suffix = types[kind].path
  return cleaned.endsWith(suffix) ? cleaned.slice(0, -suffix.length).replace(/\/+$/, '') : cleaned
}
const isOllamaAddress = (value) => {
  const normalized = (value || '').trim().replace(/\/+$/, '')
  if (!normalized) return false
  if (original.value?.ollamaBaseUrl && normalized === original.value.ollamaBaseUrl) return true
  return /^http:\/\/(127\.0\.0\.1|localhost|host\.docker\.internal):11434(\/v1)?$/i.test(normalized)
}
const isSameAddress = (kind) =>
  normalizeBaseUrl(kind, drafts.value[kind].baseUrl) === (endpoint(kind)?.baseUrl || '')
const keepKey = computed(() => endpoint(active.value)?.hasApiKey && isSameAddress(active.value))
const isOllamaActive = computed(
  () => current.value?.enabled && isOllamaAddress(current.value.baseUrl),
)
const isCloudActive = computed(
  () => current.value?.enabled && !isOllamaAddress(current.value.baseUrl) && !privateMode.value,
)

function clearFeedback() {
  tested.value = false
  error.value = ''
}
function selectTab(kind) {
  active.value = kind
  clearFeedback()
}
async function load() {
  busy.value = 'load'
  clearFeedback()
  try {
    const config = await getChatConfig()
    original.value = config
    privateMode.value = !!config.privateMode
    for (const kind in types) {
      const { baseUrl = '', model = '', hasApiKey } = endpoint(kind) || {}
      drafts.value[kind] = {
        baseUrl,
        model,
        apiKey: '',
        enabled:
          !!(baseUrl || model || hasApiKey) ||
          (kind === 'chat' && !config.overridden && !config.privateMode),
      }
      if (isOllamaAddress(baseUrl)) {
        ollamaMemory.value[kind] = { baseUrl, model }
        cloudMemory.value[kind] = { baseUrl: '', model: '' }
      } else {
        cloudMemory.value[kind] = { baseUrl, model }
        ollamaMemory.value[kind] = {
          baseUrl: config.ollamaBaseUrl || '',
          model: types[kind].ollama || '',
        }
      }
    }
  } catch (e) {
    error.value = e.message || '无法读取模型设置'
  } finally {
    busy.value = ''
  }
}
function useCloud() {
  if (privateMode.value) return
  clearFeedback()
  const kind = active.value
  if (isOllamaAddress(current.value.baseUrl)) {
    ollamaMemory.value[kind] = {
      baseUrl: current.value.baseUrl.trim() || original.value.ollamaBaseUrl,
      model: current.value.model.trim() || info.value.ollama,
    }
  }
  const saved = cloudMemory.value[kind] || { baseUrl: '', model: '' }
  Object.assign(current.value, {
    baseUrl: saved.baseUrl,
    model: saved.model,
    apiKey: '',
    enabled: true,
  })
}
function useOllama() {
  clearFeedback()
  const kind = active.value
  if (
    !isOllamaAddress(current.value.baseUrl) &&
    (current.value.baseUrl.trim() || current.value.model.trim())
  ) {
    cloudMemory.value[kind] = {
      baseUrl: current.value.baseUrl.trim(),
      model: current.value.model.trim(),
    }
  }
  const saved = ollamaMemory.value[kind] || {}
  const nextModel = isOllamaAddress(current.value.baseUrl)
    ? current.value.model.trim() || info.value.ollama
    : saved.model || info.value.ollama
  Object.assign(current.value, {
    baseUrl: saved.baseUrl || original.value.ollamaBaseUrl,
    model: nextModel,
    apiKey: '',
    enabled: true,
  })
}
function payload(kind) {
  const draft = drafts.value[kind]
  if (!draft.enabled) return { enabled: false, baseUrl: '', model: '', apiKey: '' }
  return {
    enabled: true,
    baseUrl: draft.baseUrl.trim(),
    model: draft.model.trim(),
    apiKey: draft.apiKey.trim() || (isSameAddress(kind) && endpoint(kind)?.hasApiKey ? null : ''),
  }
}
function validate(kind) {
  const model = payload(kind)
  if (model.enabled && (!model.baseUrl || !model.model)) {
    selectTab(kind)
    error.value = types[kind].name + '模型需要填写 API 地址和模型名称，暂不使用可关闭此项。'
    return false
  }
  return true
}
async function test() {
  if (busy.value || !validate(active.value)) return
  busy.value = 'test'
  clearFeedback()
  try {
    await testModelConnection({
      ...payload(active.value),
      kind: active.value,
      privateMode: privateMode.value,
    })
    tested.value = true
  } catch (e) {
    error.value = e.message || '连接测试失败'
  } finally {
    busy.value = ''
  }
}
async function submit(reset = false) {
  if (busy.value || !original.value) return
  if (reset) {
    const msg = original.value.privateMode
      ? '将清除全部界面设置并退出完全私有模式，恢复服务器默认服务。确认恢复？'
      : '将清除全部界面设置，恢复服务器默认模型配置。确认恢复？'
    if (!window.confirm(msg)) return
  } else {
    if (!Object.keys(types).every(validate)) return
    if (
      original.value.privateMode &&
      !privateMode.value &&
      !window.confirm('退出完全私有模式后，文档内容可能发送至外部服务。确认继续？')
    )
      return
    const embedding = payload('embedding')
    if (
      embedding.enabled &&
      (!isSameAddress('embedding') || embedding.model !== original.value.embedding?.model) &&
      !window.confirm('将使用新的向量服务处理已有知识库的文档切片，可能产生费用。确认保存？')
    )
      return
  }
  busy.value = 'save'
  clearFeedback()
  try {
    if (reset) await resetChatConfig()
    else
      await saveChatConfig({
        ...payload('chat'),
        embedding: payload('embedding'),
        rerank: payload('rerank'),
        privateMode: privateMode.value,
      })
    emit('saved', reset)
  } catch (e) {
    error.value = e.message || '保存失败，请稍后重试'
  } finally {
    busy.value = ''
  }
}
onMounted(() => {
  dialog.value.showModal()
  load()
})
</script>

<template>
  <dialog
    ref="dialog"
    aria-labelledby="chat-config-title"
    @cancel.prevent="busy !== 'save' && emit('close')"
  >
    <form autocomplete="off" @submit.prevent="submit()" @input="clearFeedback">
      <header>
        <div>
          <h2 id="chat-config-title">AI 模型配置中心</h2>
          <p>所有知识库共用。密钥加密保存在服务器上，支持云端 API 与本地 Ollama 切换。</p>
        </div>
        <button
          type="button"
          class="btn btn-ghost btn-sm"
          aria-label="关闭"
          :disabled="busy === 'save'"
          @click="emit('close')"
        >
          <BaseIcon name="x" :size="16" />
        </button>
      </header>
      <fieldset v-if="original && current" :disabled="!!busy">
        <label class="privacy" :class="{ secure: privateMode }">
          <BaseIcon name="shield" :size="19" />
          <span
            ><strong>完全私有模式</strong>
            <small>{{
              privateMode
                ? '仅允许本机、Docker 宿主机和私有 IP，关闭外部 PDF 解析。'
                : '关闭时可使用云端 API，请只连接可信服务。'
            }}</small>
          </span>
          <input v-model="privateMode" data-testid="private-mode" type="checkbox" role="switch" />
        </label>
        <nav aria-label="选择模型类型">
          <button
            v-for="(type, kind) in types"
            :key="kind"
            type="button"
            :data-testid="'model-' + kind"
            :aria-pressed="active === kind"
            @click="selectTab(kind)"
          >
            <BaseIcon :name="type.icon" :size="15" />{{ type.name }}
            <i
              :class="{ on: drafts[kind].enabled }"
              :title="drafts[kind].enabled ? '启用' : '停用'"
            ></i>
          </button>
        </nav>
        <div class="row">
          <label class="enable"
            ><input v-model="current.enabled" type="checkbox" data-testid="model-enabled" />启用{{
              info.name
            }}模型</label
          >
          <div v-if="info.ollama" class="provider-switch" role="group" aria-label="模型部署方式">
            <button
              type="button"
              data-testid="provider-cloud"
              :aria-pressed="isCloudActive"
              :disabled="privateMode"
              :title="
                privateMode
                  ? '完全私有模式下禁用云端 API，可手动填写内网地址或选本地 Ollama'
                  : '切换为云端 OpenAI 兼容 API'
              "
              @click="useCloud"
            >
              云端 API
            </button>
            <button
              type="button"
              data-testid="ollama"
              :aria-pressed="isOllamaActive"
              @click="useOllama"
            >
              <BaseIcon name="server" :size="13" />本地 Ollama
            </button>
          </div>
        </div>
        <p>{{ info.hint }}</p>
        <template v-if="current.enabled">
          <label
            >API 地址（Base URL）
            <input
              v-model="current.baseUrl"
              type="url"
              maxlength="2048"
              :placeholder="privateMode ? original.ollamaBaseUrl : 'https://api.example.com/v1'"
            />
            <small
              >自动追加 {{ info.path }}。<template v-if="isOllamaAddress(current.baseUrl)"
                >请确认宿主机已运行 Ollama 并安装所选模型。</template
              ></small
            >
          </label>
          <label
            >模型名称
            <input
              v-model="current.model"
              type="text"
              maxlength="256"
              :placeholder="'例如 ' + info.example"
            />
          </label>
          <label
            >API Key
            <input
              v-model="current.apiKey"
              type="password"
              autocomplete="new-password"
              maxlength="4096"
              :placeholder="keepKey ? '已配置，留空保留原密钥' : '输入 API Key，免密本地服务可留空'"
            />
            <small v-if="endpoint(active)?.hasApiKey && !keepKey"
              >地址已更改，请重新输入密钥。免密的本地服务可留空。</small
            >
          </label>
          <div class="probe">
            <button
              type="button"
              data-testid="test-connection"
              class="btn btn-ghost btn-sm"
              @click="test"
            >
              {{ busy === 'test' ? '测试中…' : '测试连接' }}
            </button>
            <small v-if="tested" class="ok" role="status">连接成功，模型已响应</small>
            <small v-else-if="original.privateMode && !privateMode"
              >保存并退出私有模式后才能测试云端服务。</small
            >
            <small v-else>仅发送测试文本，不使用知识库内容。</small>
          </div>
        </template>
        <p v-else class="off">保存后将停用{{ info.name }}模型，并移除该项的界面密钥。</p>
      </fieldset>
      <p v-else-if="busy" role="status">正在读取设置…</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <footer>
        <button
          v-if="original?.overridden"
          class="btn btn-ghost btn-sm reset"
          type="button"
          :disabled="!!busy"
          @click="submit(true)"
        >
          恢复默认
        </button>
        <button
          class="btn btn-ghost btn-sm"
          type="button"
          :disabled="busy === 'save'"
          @click="emit('close')"
        >
          取消
        </button>
        <button v-if="original" class="btn btn-primary btn-sm" type="submit" :disabled="!!busy">
          {{ busy === 'save' ? '保存中…' : '保存全部设置' }}
        </button>
        <button v-else-if="!busy" class="btn btn-primary btn-sm" type="button" @click="load">
          重新加载
        </button>
      </footer>
    </form>
  </dialog>
</template>

<style scoped>
dialog {
  width: min(530px, 94vw);
  max-height: 94dvh;
  padding: 0;
  color: var(--text);
  background: var(--bg);
  border: 1px solid var(--border-strong);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-soft);
}
dialog::backdrop {
  background: rgba(4, 6, 16, 0.62);
  backdrop-filter: blur(5px);
}
form,
fieldset,
label {
  display: grid;
  min-width: 0;
  gap: 7px;
}
form {
  padding: 22px;
  gap: 16px;
  background: var(--panel);
  font-size: 13px;
}
fieldset {
  border: 0;
  padding: 0;
  margin: 0;
  gap: 13px;
  grid-template-columns: minmax(0, 1fr);
}
header,
footer,
.row,
.enable,
.privacy,
.probe,
nav button {
  display: flex;
  align-items: center;
  gap: 8px;
}
header,
.row {
  justify-content: space-between;
}
h2,
p {
  margin: 0;
}
h2 {
  font-size: 18px;
  margin-bottom: 4px;
}
p,
small {
  font-size: 12px;
  color: var(--muted);
  overflow-wrap: anywhere;
}
.privacy {
  padding: 12px;
  gap: 12px;
  border: 1px solid var(--border);
  border-radius: 12px;
  background: var(--panel-2);
  cursor: pointer;
}
.privacy span {
  flex: 1;
}
.privacy small {
  display: block;
  margin-top: 2px;
}
.privacy.secure {
  border-color: color-mix(in srgb, var(--ok) 50%, transparent);
}
.secure,
.ok {
  color: var(--ok);
}
[role='switch'] {
  appearance: none;
  width: 36px;
  height: 21px;
  background: var(--muted-2);
  border-radius: 20px;
  cursor: pointer;
  padding: 3px;
}
[role='switch']::before {
  content: '';
  display: block;
  background: white;
  width: 15px;
  height: 15px;
  border-radius: 50%;
}
[role='switch']:checked {
  background: var(--ok);
}
[role='switch']:checked::before {
  transform: translateX(15px);
}
nav {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  padding: 4px;
  background: var(--bg);
  border-radius: 10px;
}
nav button {
  border: none;
  border-radius: 8px;
  background: transparent;
  color: var(--muted);
  padding: 9px 0;
  justify-content: center;
  cursor: pointer;
}
nav button[aria-pressed='true'] {
  color: var(--text);
  background: var(--panel-2);
  box-shadow: inset 0 0 0 1px var(--border-strong);
}
i {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--muted-2);
}
i.on {
  background: var(--ok);
}
.enable {
  cursor: pointer;
}
.provider-switch {
  display: inline-flex;
  padding: 2px;
  gap: 2px;
  background: var(--bg);
  border: 1px solid var(--border);
  border-radius: 8px;
}
.provider-switch button {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted);
  padding: 5px 9px;
  font-size: 12px;
  cursor: pointer;
}
.provider-switch button[aria-pressed='true'] {
  color: var(--text);
  background: var(--panel-2);
  box-shadow: inset 0 0 0 1px var(--border-strong);
}
.provider-switch button:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}
input[type='checkbox'] {
  margin: 0;
  accent-color: var(--brand);
}
input:not([type='checkbox']) {
  min-width: 0;
  width: 100%;
  background: var(--panel-2);
  border: 1px solid var(--border-strong);
  border-radius: 9px;
  padding: 9px 11px;
}
[role='alert'] {
  color: var(--bad);
}
.off {
  padding: 20px 0;
}
footer {
  justify-content: flex-end;
  flex-wrap: wrap;
  padding-top: 16px;
  border-top: 1px solid var(--border);
}
.reset {
  margin-right: auto;
}
@media (max-width: 480px) {
  form {
    padding: 15px;
    gap: 12px;
  }
  fieldset {
    gap: 11px;
  }
  nav button {
    gap: 5px;
    font-size: 12px;
  }
  .row {
    flex-wrap: wrap;
  }
}
</style>
