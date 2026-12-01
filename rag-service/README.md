# file-hub RAG Companion Service (`rag-service`)

独立的 Python FastAPI 文档解析、混合检索与流式问答子服务，作为 `file-hub` 的方案 A 伴生组件运行。

## 核心特性
- **多格式轻量解析**：支持 Markdown（保留标题路径）、TXT、常见源码、CSV/JSON/YAML、文字版 PDF（保留页码）、DOCX、XLSX、PPTX；预留 `EXTERNAL_PARSER_URL` 对接 MinerU/Docling OCR。
- **按 `file_hash` 去重缓存**：重复上传或跨知识库共享同一文件时，复用已有切片与向量，零重复解析与零重复调 Embedding API。
- **断网/异常降级**：文档解析后优先写入 SQLite FTS5（支持中文 bigram 分词），即使外部 Embedding 不可用也能立即进行关键词检索（`FTS_ONLY`），恢复后后台自动补建向量（`READY`）。
- **双模式检索存储**：
  - `QDRANT_MODE=local`：桌面单机模式，零外部容器，向量与 FTS5 均落本地 SQLite。
  - `QDRANT_MODE=server`：团队模式，向量写入 Qdrant Server（强 `kb_id` 过滤），FTS5 提供 BM25 融合召回。

## 本地启动（桌面版）
在仓库根目录运行：
- Windows PowerShell: `./scripts/start-rag-desktop.ps1`
- macOS / Linux: `./scripts/start-rag-desktop.sh`
