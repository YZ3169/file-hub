export const DEFAULT_MAX_TEXT_EDIT_BYTES = 5 * 1024 * 1024

export const DEFAULT_TEXT_EDITABLE_EXTENSIONS = [
  'md',
  'markdown',
  'txt',
  'log',
  'csv',
  'tsv',
  'json',
  'yml',
  'yaml',
  'toml',
  'ini',
  'conf',
  'properties',
  'env',
  'xml',
  'html',
  'htm',
  'css',
  'scss',
  'less',
  'js',
  'mjs',
  'cjs',
  'ts',
  'tsx',
  'jsx',
  'vue',
  'java',
  'kt',
  'kts',
  'py',
  'go',
  'rs',
  'c',
  'h',
  'cpp',
  'hpp',
  'cs',
  'sh',
  'bash',
  'zsh',
  'bat',
  'cmd',
  'ps1',
  'sql',
  'gradle',
  'dockerfile',
]

export const QUICK_DOC_EXTENSIONS = [
  { ext: 'md', label: '.md' },
  { ext: 'txt', label: '.txt' },
  { ext: 'json', label: '.json' },
  { ext: 'yaml', label: '.yaml' },
  { ext: 'csv', label: '.csv' },
  { ext: 'sql', label: '.sql' },
  { ext: 'py', label: '.py' },
  { ext: 'js', label: '.js' },
]

const SPECIAL_TEXT_NAMES = new Set(['readme', 'license', 'dockerfile', 'makefile'])

export function extensionOf(fileName) {
  const name = String(fileName || '').trim()
  const dot = name.lastIndexOf('.')
  if (dot <= 0 || dot === name.length - 1) return ''
  return name.slice(dot + 1).toLowerCase()
}

export function isMarkdownFile(fileName) {
  const ext = extensionOf(fileName)
  return ext === 'md' || ext === 'markdown'
}

export function isTextEditableFile(fileName, allowedExtensions = null) {
  const name = String(fileName || '').trim()
  if (!name) return false
  const ext = extensionOf(name)
  if (!ext) {
    return SPECIAL_TEXT_NAMES.has(name.toLowerCase())
  }
  const list =
    Array.isArray(allowedExtensions) && allowedExtensions.length
      ? allowedExtensions
      : DEFAULT_TEXT_EDITABLE_EXTENSIONS
  return list.some((item) => String(item).toLowerCase() === ext)
}

export function applyExtensionToName(rawName, ext) {
  const cleanExt = String(ext || '')
    .replace(/^\.+/, '')
    .toLowerCase()
  const trimmed = String(rawName || '').trim()
  if (!trimmed || !cleanExt) return trimmed
  const dot = trimmed.lastIndexOf('.')
  if (dot > 0 && dot < trimmed.length - 1) {
    return `${trimmed.slice(0, dot)}.${cleanExt}`
  }
  return `${trimmed.replace(/\.+$/, '')}.${cleanExt}`
}

export function resolveCreateFileName(rawName, fallbackExt = 'md') {
  const trimmed = String(rawName || '').trim()
  if (!trimmed) return ''
  const ext = extensionOf(trimmed)
  if (ext || SPECIAL_TEXT_NAMES.has(trimmed.toLowerCase())) {
    return trimmed
  }
  const cleanExt = String(fallbackExt || 'md')
    .replace(/^\.+/, '')
    .toLowerCase()
  return `${trimmed.replace(/\.+$/, '')}.${cleanExt}`
}
