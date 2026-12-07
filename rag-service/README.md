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

## AI 模型配置中心

桌面版和联机版均可用系统管理员账号打开「知识库」，点击顶部的「AI 模型配置中心」统一管理以下设置（所有知识库共用）：

- **三类模型独立启停**：支持对话（`/chat/completions`）、Embedding 向量（`/embeddings`）和 Rerank 重排序（`/rerank`）模型独立启用、停用与配置。公网地址需使用 HTTPS，本地免密服务可留空 API Key。
- **云端 API / 本地 Ollama 切换**：对话与向量模型支持一键切换本地 Ollama（Docker 容器内自动使用 `host.docker.internal:11434/v1`，桌面离线版使用 `127.0.0.1:11434/v1`）与云端 OpenAI 兼容服务。
- **测试连接**：使用固定短文本探测对应接口，不会读取知识库文档，也不会落盘保存密钥。
- **完全私有模式**：开启后，服务端强制仅允许本机回环、Docker 宿主机与 RFC1918/ULA 私有 IP，同时关闭系统代理、禁止跳转并停用外部 PDF 解析，确保文档数据不外发。
- **向量安全切换**：更换向量模型或服务地址后自动保留全文检索（FTS5），并按新模型在后台异步补建向量；仅修改对话或重排模型时不会失效已有向量。

修改模型名称时可留空保留原密钥，更换服务地址时须重新输入密钥。界面配置使用从 `RAG_INTERNAL_SECRET` 派生的密钥加密保存在 RAG SQLite 数据库中，优先于环境变量；点击「恢复默认」可清除全部界面设置并恢复启动默认配置。请妥善保管内部密钥，轮换后需重新配置或恢复默认。
