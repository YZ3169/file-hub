# file-hub

自研存储语义的大文件传输、网盘工作台与私有 RAG 知识库服务。

**[下载 Windows 单机版](https://github.com/YZ3169/file-hub/releases/latest)** · [联机版部署与下载](#online-client) · [历史版本](https://github.com/YZ3169/file-hub/releases) · [设计取舍与面试追问](docs/DESIGN.md)

不同于简单封装 OSS SDK，`file-hub` 自己实现了内容寻址、分片状态机、原子流式合并、坏片自愈与并发去重，并通过无 `File`/`Path` 耦合的 `StorageBackend` 接口可插拔切换本地磁盘或 S3 / MinIO / OSS。前端 Vue 3 工作台构建后直接打进 Spring Boot JAR（`src/main/resources/static/`），**单进程即可交付完整服务**；同时提供内置 H2 的 **Windows 单机桌面版** 与约 884 KB 的 **轻量联机版客户端**。

---

## 核心能力

| 痛点 / 场景 | 本项目实现 |
|---|---|
| 大文件上传超时、413、断线重来 | 5 MB 分片并发上传（1–8 可调、支持限速）、基于磁盘分片对账的断点续传、文件夹递归上传与相对路径保留 |
| 传输静默损坏或落盘后损坏 | Web Worker 增量 SHA-256 + 单片 SHA-256 复算；传输坏片返回 `30004` 仅重传该片，合并检出坏片返回 `30005` 最多自愈 2 轮 |
| 重复文件占满磁盘 | 全局内容寻址 `(hash, size)`：上传前秒传、并发上传后去重、按引用计数安全删盘 |
| 权限隔离与外部安全分享 | 不透明 Bearer Token、单端互踢开关、5 分钟短期下载票据、提取码/免密/限次分享与一键转存、联机强制登录 + 会话绑定 Cookie |
| 日常网盘与团队协作 | 在线预览（音视频 Range / 图片 / PDF / 代码文本 / SVG 沙箱）、目录树与流式 Zip 打包、30 天回收站、用户配额、WebDAV (`/dav/*`)、操作审计 |
| 私有文档检索与问答（RAG） | 独立 `rag-service/` FastAPI 子服务：个人/团队知识库、检索前 ACL、只读预览 + 审批编辑覆盖、多格式解析与 FTS5 降级 |

---

## 系统架构

```text
Vue 3 工作台（web/ -> static/） | 轻量联机客户端（WebView2） | WebDAV（/dav/*）
   │  ① Worker 增量 SHA-256 -> init / chunk (5MB) / status / complete
   │  ② Range 下载与在线预览 | 分享提取 | 知识库检索问答（/api/kb/**, /api/rag/**）
   ▼
Spring Boot 3 (Java 17)  ── Spring Security / Bearer / 限流 / 审计 / 指标
   ├── FileStorageService  （秒传 / 幂等合并 / 文件与内容读写锁 / 完整性校验）
   ├── StorageBackend      （LocalDiskStorage | S3StorageBackend）
   ├── MySQL 8 / 桌面 H2   （file_info, file_chunk, file_share, kb_space, rag_outbox_event ...）
   ├── Redis 7（集群可选） （Redisson 分布式读写锁 + Lua 原子限流）
   └── rag-service（可选） （Python FastAPI + SQLite FTS5 + Qdrant 向量检索）
```

> 17 条存储与并发设计取舍、表结构/索引依据、已知不足与 14 个核心追问见 **[docs/DESIGN.md](docs/DESIGN.md)**。

---

## 快速开始

### 1. Windows 单机桌面版（免装 MySQL / Docker / Java）

适合个人本机使用：内置 H2 数据库与精简 JRE，仅监听 `127.0.0.1:18080`，通过 WebView2 独立窗口运行。

- **下载**：在 [Releases](https://github.com/YZ3169/file-hub/releases/latest) 的 **Assets** 中选 `FileHub-<版本>.msi`（向导安装，无需管理员权限；安装目录填上级目录即可自动建 `FileHub` 子目录）或 `FileHub-<版本>-portable.zip`（完整解压后运行 `FileHub.exe`）。不要下载 `Source code`。
- **首次使用**：注册的**第一个账号自动成为管理员**；关闭窗口支持最小化到托盘，托盘支持开机自启；顶栏支持本地目录单向增量同步备份。
- **数据与备份**：所有数据独立保存在 `%LOCALAPPDATA%\FileHubData`（`db/`、`storage/`、`logs/`），与安装目录分离；卸载程序不删用户数据，升级只需安装更高版本号 MSI。
- **离线个人知识库**：桌面端自动生成内部密钥后，运行 `scripts/start-rag-desktop.ps1`（或 `.sh`）启动本地 `rag-service`。系统管理员在「知识库 → AI 模型配置中心」统一配置对话、向量、重排序模型，支持云端 API / 本地 Ollama 切换、连接测试与完全私有模式。详见 [AI 模型配置中心](rag-service/README.md#ai-模型配置中心)。

<details>
<summary>从源码构建桌面安装包 / 触发 GitHub Release</summary>

前置：JDK 17、Node/npm、Maven、Windows `.NET 4.x (csc.exe)`、WiX Toolset 3.x（可解压便携版至 `D:/Tools/wix314`）。

```bash
WIX_BIN=D:/Tools/wix314 bash scripts/package-desktop.sh
# 产物：build/desktop/dist/FileHub/FileHub.exe 与 build/desktop/dist/FileHub-1.1.1.msi
```

将 `pom.xml` 版本与标签对齐后推 tag（`git tag v1.1.1 && git push origin v1.1.1`），`.github/workflows/release-desktop.yml` 会自动构建并发布 MSI 与便携 ZIP。

</details>

---

### 2. Docker 部署与本机联机（含轻量 Windows 客户端）

<a id="online-client"></a>

#### 2.1 本机 Docker 联机服务端 + 轻量客户端（推荐个人/小团队互通）

一台电脑（或云服务器）跑 Docker 集中存储所有数据，其他人安装约 **884 KB** 的轻量联机版 `FileHub.exe`（不含本地后端与 Java）双击即连。

1. 复制 `.env.online.example` 为仓库根目录 `.env`（已被 `.gitignore` 忽略），将密码与随机密钥占位符替换为强随机值。模板默认启用：
   - 独立项目名 `COMPOSE_PROJECT_NAME=file-hub-online`（独立数据卷，不碰已有卷）
   - 回环绑定 `127.0.0.1:8081` + `FILE_HUB_TRUST_FORWARDED_HEADERS=true`
   - 单人默认配额 **500 MiB**（`FILE_HUB_DEFAULT_QUOTA_BYTES=524288000`，管理员后台可单独调额）
   - **单端互踢**（`FILE_HUB_AUTH_SINGLE_SESSION=true`）与 **分享必须登录**（`FILE_HUB_SHARE_REQUIRE_AUTH=true`）
2. 启动联机服务端：
   ```bash
   docker compose --env-file .env config -q
   docker compose --profile rag up -d --build
   docker compose ps
   ```
3. 映射公网固定 HTTPS 入口（例如主机安装 Tailscale 后执行 `tailscale funnel --bg 8081`，用 `tailscale funnel status` 查看 `https://<主机>.<网络>.ts.net`）。
4. 打包轻量联机客户端（Git Bash）：
   ```bash
   bash scripts/build-client.sh "https://机器名.网络名.ts.net"
   ```
   产物在 `build/client/`：
   - `FileHub-client-1.1.1.msi`（约 884 KB，中文向导安装，选择上级目录时自动建 `FileHubClient` 子目录，自动建桌面/开始菜单快捷方式，无需管理员权限）
   - `FileHub-client-win64.zip`（约 288 KB，便携免安装版）

   打包成功后，`build/client/public/` 会同步生成安装包与 `SHA256SUMS`，Compose 通过只读挂载提供 `/downloads/*`，Docker 下载页 `/download.html` 会自动显示「联机版 · 连接本站」及文件大小与 SHA-256 校验值；缺少 WiX 时仅提供 ZIP。单机版入口仍指向 GitHub Releases。

   分发后对方双击安装即可直接注册/登录，也可用任意浏览器直接访问同一 HTTPS 地址。主机离线时窗口提供「重新连接」；后续更换服务器可重新打包或通过托盘「修改服务器地址…」覆盖（保存在 `%LOCALAPPDATA%\FileHubClient\server.url`）。

#### 2.2 其他 Docker 组合

```bash
# 标准单机（MySQL 8 + Redis 7 + app）
export MYSQL_ROOT_PASSWORD='强口令' MYSQL_APP_PASSWORD='强口令' FILE_HUB_ADMIN_PASSWORD='强口令'
docker compose up -d --build

# 双实例集群（8081/8082 共用 MySQL + Redis 分布式锁 + 共享 file-data 卷）
docker compose -f docker-compose.cluster.yml up -d --build

# S3 / MinIO 存储后端（Console 9001 / API 9000）
export FILE_HUB_STORAGE_TYPE=s3 FILE_HUB_S3_ENDPOINT=http://minio:9000 \
       FILE_HUB_S3_ACCESS_KEY=minioadmin FILE_HUB_S3_SECRET_KEY=minioadmin
docker compose --profile s3 up -d --build
```

> `schema.sql` 仅在首次初始化空 MySQL 卷时执行；已有库升级请按序执行幂等脚本 `scripts/migrate-v*.sql`（切勿使用 `docker compose down -v` 删除数据卷）。

---

### 3. 本地源码开发

```bash
# 1. 初始化 MySQL 8（已有旧库请按版本依次执行 scripts/migrate-v2~v9-*.sql，均幂等）
mysql -uroot -p < src/main/resources/schema.sql

# 2. 启动后端（静态前端已内置于 jar；Windows 下必须加 -Dfile.encoding=UTF-8）
export MYSQL_PWD='数据库口令'
export FILE_HUB_ADMIN_PASSWORD='管理员口令（至少8位）'
mvn clean package -DskipTests
java -Dfile.encoding=UTF-8 -jar target/file-hub-1.1.1.jar
# -> http://127.0.0.1:8081（Vue 工作台） | /classic.html（原始单页演示）

# 3. 前端开发与构建（build 直接输出到 ../src/main/resources/static/）
cd web && npm ci && npm run dev
```

---

## 核心接口与配置

除 `/api/auth/login`、`/api/auth/register`、`/api/file/config`、`/actuator/health` 与静态资源外，`/api/**` 均需 `Authorization: Bearer <token>`。

| 模块 | 主要接口 |
|---|---|
| 认证与账号 | `POST /api/auth/register`、`login`、`logout`、`password`；`GET /api/auth/me` |
| 分片上传与文件 | `GET /api/file/config`、`check`、`{id}/status`、`list`、`stats`；`POST /api/file/init`、`chunk`、`{id}/complete`；`DELETE /api/file/{id}` |
| 下载、预览与目录 | `GET /api/file/{id}/download-ticket`、`download`（支持 `inline=true` 与单/多段 Range）；`tree`、`folder`、`move`、`batch/*`、`zip-ticket`、`zip` |
| 回收站与分享 | `/api/file/{id}/trash`、`restore`、`/api/file/trash`；`POST/GET/DELETE /api/share/**`；`/api/public/share/{token}`、`verify` |
| RAG 知识库 | `/api/kb/**`（空间、成员、目录自动同步、只读预览与编辑审批）、`/api/rag/**`（检索与流式问答） |
| WebDAV 与运维 | `/dav/*`（RFC 4918）；`GET /api/audit/logs`；`ADMIN`：`/api/admin/users/**`、`/api/admin/integrity/scan\|repair` |

### 常用配置与环境变量

| 配置项 / 环境变量 | 默认值 | 说明 |
|---|---|---|
| `FILE_HUB_ROOT` / `file-hub.root` | `D:/Projects/file-hub-data` | 本地存储根目录（容器内 `/data`） |
| `FILE_HUB_STORAGE_TYPE` | `local` | `local` 或 `s3`（配合 `FILE_HUB_S3_*` 对接 MinIO/OSS/COS） |
| `FILE_HUB_DEFAULT_QUOTA_BYTES` | `-1` | 新用户默认配额（字节，`-1` 不限；联机模板 `524288000` 即 500 MiB） |
| `FILE_HUB_AUTH_SINGLE_SESSION` | `false` | 设为 `true` 时同账号后登录自动踢出旧设备会话 |
| `FILE_HUB_SHARE_REQUIRE_AUTH` | `false` | 设为 `true` 时访问/校验/下载分享链接也必须先登录 |
| `FILE_HUB_SHARE_PEPPER` | 空 | 提取码服务器端 Pepper（修改会使既有提取码失效） |
| `FILE_HUB_TRUST_FORWARDED_HEADERS` | `false` | 仅在可信反代（如绑定 `127.0.0.1` 的 Tailscale Funnel）后开启 |
| `FILE_HUB_BIND_HOST` / `FILE_HUB_PORT` | `0.0.0.0` / `8081` | Docker 宿主机监听地址与端口（联机模板绑定 `127.0.0.1`） |
| `FILE_HUB_CLUSTER_ENABLED` / `FILE_HUB_REDIS_ADDRESS` | `false` / `redis://127.0.0.1:6379` | 开启多实例 Redisson 分布式锁与 Redis 限流 |
| `FILE_HUB_RAG_ENABLED` / `FILE_HUB_RAG_INTERNAL_SECRET` | `false` / 空 | 启用 RAG 知识库与内部服务鉴权密钥 |
| `FILE_HUB_DOCS_PUBLIC` | `false` | Swagger/OpenAPI 默认仅 `ADMIN` 可访问；设为 `true` 公开 |
| `SPRING_PROFILES_ACTIVE=json` | 未启用 | 输出单行 JSON 日志（含 `requestId` / `traceId` / `spanId`） |

---

## 运维与观测

- **健康探针**：`GET /actuator/health`（公开，含 `storage` 写权限与集群 Redis 探针）、`liveness`、`readiness`、`info`。
- **指标与文档**：`GET /actuator/metrics`、`/actuator/prometheus`（仅 `ADMIN`），暴露 `filehub.upload.*`、`filehub.chunk.*`、`filehub.cleanup.*`、`filehub.rate_limit.rejected{scope}`；`/swagger-ui.html` 与 `/v3/api-docs` 默认仅 `ADMIN`。
- **链路与脱敏**：所有响应头回写 `X-Request-Id`（含 401/403/429），结合 Micrometer Tracing (Brave) 写入 MDC；日志绝不记录密码、Token 与下载票据。

---

## 验证、CI 与实测数据

```bash
mvn test                                                              # 187 项后端单元/集成测试
cd web && npm run lint && npm run format:check && npm run test:unit && npm run build  # 246 项前端测试 + 静态构建
cd rag-service && PYTHONPATH=. pytest -q                              # 50 项 RAG 服务单元测试
bash scripts/e2e-test.sh                                              # 单机端到端（含 120MB 上传/坏片自愈/WebDAV）
bash scripts/e2e-cluster.sh                                           # 双实例 + Redis 集群端到端
bash scripts/bench.sh 1000 4                                          # 吞吐基准测试
```

`.github/workflows/ci.yml` 在每次 Push / PR 上运行 9 项任务：`mvn test`、前端 Lint/格式/单测/构建、`rag-service` pytest、Playwright `ui-e2e`、单机 `e2e`、双实例 `e2e-cluster`、`s3-minio-e2e`、数据库幂等迁移校验（`v8` + `v9`）及主服务/RAG 双 Docker 镜像构建。

### 本机基准数据（Windows 11 / JDK 17 / MySQL 8.0.45 / 单实例 / 5MB 分片 × 4 并发）

| 文件大小 | 分片数 | 分片上传 | 服务端合并（含逐片+整文件复算） | 合计 | 端到端吞吐 |
|---|---:|---:|---:|---:|---:|
| 300 MB | 60 | 8.80 s | 2.70 s | 11.50 s | **26.1 MB/s** |
| 1000 MB | 200 | 37.05 s | 9.16 s | 46.21 s | **21.6 MB/s** |

- 两次下载回传文件 SHA-256 与源文件完全一致；1 GB 文件命中秒传传输量为 0（服务端单次约 21–23 ms）。吞吐瓶颈在本机磁盘 IO 与双次校验，非服务端业务逻辑。

---

> **关于 AI 辅助研发**
> 本项目在个人设计约束下借助 AI 辅助编码完成，我对其逐模块阅读、调试、修改并跑通全部测试与真实部署验收。如果你对任何架构取舍或实现细节感兴趣，欢迎查看 [设计取舍与追问清单](docs/DESIGN.md)。
