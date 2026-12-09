<script setup>
import { computed } from 'vue'
import { parseMarkdown } from '../lib/markdown'

const props = defineProps({
  source: { type: String, default: '' },
  emptyText: { type: String, default: '' },
  testId: { type: String, default: 'markdown-preview' },
})

const blocks = computed(() => (props.source ? parseMarkdown(props.source) : []))
</script>

<template>
  <div class="markdown-body" :data-testid="testId">
    <p v-if="!blocks.length && emptyText" class="md-empty">{{ emptyText }}</p>
    <template v-for="(block, bIdx) in blocks" :key="bIdx">
      <component :is="`h${block.level}`" v-if="block.type === 'heading'" class="md-h">
        <template v-for="(run, rIdx) in block.runs" :key="rIdx">
          <code v-if="run.type === 'code'" class="md-inline-code">{{ run.text }}</code>
          <a
            v-else-if="run.type === 'link'"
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
            v-else-if="run.type === 'link'"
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
            <code v-if="run.type === 'code'" class="md-inline-code">{{ run.text }}</code>
            <a
              v-else-if="run.type === 'link'"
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
            <code v-if="run.type === 'code'" class="md-inline-code">{{ run.text }}</code>
            <a
              v-else-if="run.type === 'link'"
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
            v-else-if="run.type === 'link'"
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
</template>

<style scoped>
.markdown-body {
  flex: 1;
  overflow: auto;
  padding: 20px 26px;
  line-height: 1.7;
  font-size: 14px;
  color: var(--text);
  word-break: break-word;
}

.md-empty {
  margin: 0;
  color: var(--muted);
  font-size: 13px;
}

.md-h {
  margin: 18px 0 8px;
  line-height: 1.35;
}

.markdown-body > .md-h:first-child {
  margin-top: 0;
}

.md-p {
  margin: 0 0 12px;
}

.md-list {
  margin: 0 0 12px;
  padding-left: 22px;
}

.md-quote {
  margin: 0 0 12px;
  padding: 8px 14px;
  border-left: 3px solid var(--brand);
  background: var(--panel);
  color: var(--muted);
  border-radius: 0 8px 8px 0;
}

.md-code-block {
  margin: 0 0 12px;
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: 9px;
  background: var(--panel);
  font-family: var(--mono);
  font-size: 12.5px;
  overflow-x: auto;
}

.md-inline-code {
  padding: 1px 5px;
  border-radius: 5px;
  background: var(--panel-2);
  font-family: var(--mono);
  font-size: 0.9em;
}

.md-hr {
  border: 0;
  border-top: 1px solid var(--border);
  margin: 16px 0;
}

.markdown-body a {
  color: var(--brand-2);
}
</style>
