# file-hub 设计取舍、架构细节与追问清单

本文档记录 `file-hub` 的核心存储与安全设计取舍、表结构与索引选型、已知边界，以及面向代码审查/技术面试的追问清单。项目概览与部署方式见 [README.md](../README.md)。

---

## 一、17 条关键设计取舍

### 1. 为什么分片总数由服务端算
`init` 请求里**没有** `chunkTotal` 字段。早期版本让前端传，结果前端向上取整算错一次，合并出来的文件就少一截，且直到最后的哈希校验才暴露。**能从 `fileSize` 和 `chunkSize` 推导出来的东西，不要让调用方传。**

### 2. 为什么判「齐没齐」以磁盘为准，而不是查数据库
`file_chunk` 表记录已上传分片，但合并前判缺片时调用 `LocalDiskStorage.listChunksOnDisk()` 扫磁盘目录。

- 数据库和磁盘可能不一致（磁盘被清理、备份恢复漏目录）。信数据库会拿缺失分片去拼坏文件；扫磁盘会如实报出缺片序号供客户端补传。**数据库是索引，磁盘才是事实。**
- `file_chunk` 表的三个职责：① 靠唯一索引 `uk_file_chunk` 保证并发上传同一分片的幂等；② 保存每片上传时服务端复算的 SHA-256，供合并阶段校验「落盘后损坏」；③ 审计与统计。

### 3. 合并为什么必须流式
```java
for (int i = 0; i < chunkTotal; i++) {
    try (InputStream in = Files.newInputStream(chunkFile(fileId, i))) {
        in.transferTo(digestOut); // 8KB 缓冲区，内存恒定
    }
}
```
2GB 文件若先读进 `byte[]` 会直接 OOM；流式合并内存占用与文件大小无关。

### 4. 边写边算摘要
合并用 `DigestOutputStream` 包装文件输出流，写盘同一遍完成整文件 SHA-256 计算，避免合并后再整盘重读一遍。

### 5. 秒传的去重不变量
**同一个 `(hash, size)` 在物理存储上只存一份成品。** 该不变量在两个时机生效：

- **上传前（秒传）**：`check` / `init` 命中有效成品记录，直接新建属于当前用户的 DONE 记录并指向已有 `storage_path`；
- **上传后（并发去重）**：两个请求并发上传同一新文件都错过秒传预检，后合并完成者发现已有同内容成品，删掉自己的临时成品并复用对方路径。

多条逻辑记录共享一份物理文件，因此删除必须按引用计数：
```java
int stillReferenced = fileInfoMapper.countByStoragePath(info.getStoragePath());
if (stillReferenced == 0) {
    storage.delete(path); // 只有最后一个引用才删物理文件
}
```

### 6. 用 SHA-256 而不是 MD5
MD5 已有实用化碰撞攻击，可能构造不同内容碰撞欺骗秒传。摘要从 32 位十六进制变为 64 位，换取抗碰撞性是划算的。

### 7. 分片上传的 `fileId` 来自客户端，必须校验
`fileId` 会拼进磁盘路径，未校验形状时 `../../` 可造成目录穿越。服务端用正则严格校验 UUID 形状（`LocalDiskStorageTest` 含 6 组对抗用例）；成品路径同理通过 `resolveSafe()` 约束在 `files/` 之内。

### 8. 成品按日期分目录
成品路径为 `files/yyyy/MM/dd/{fileId}`，避免单目录文件数上万后目录遍历退化；路径中不拼原始文件名（防止空格、编码、特殊字符与 `../` 问题），`fileId` 天然唯一。

### 9. 为什么用 `ATOMIC_MOVE`
分片落盘先写 `N.part.incoming`，校验通过后再原子重命名为 `N.part`，避免进程被杀留下半截脏分片。跨盘符不支持原子移动时，`put()` 会降级为普通 `move` 并记录日志。

### 10. 完成动作的幂等
```sql
UPDATE file_info SET storage_path = #{path}, status = 1
WHERE file_id = #{fileId} AND status = 0
```
数据库条件更新是最后一道防线；同时文件写锁把合并过程串行化，后到请求看到 `status = 1` 直接返回，不重复读取分片。

### 11. 分片级校验：错误在最小粒度暴露
每片上传携带 `chunkHash`，服务端通过 `DigestInputStream` 边写边算：
- 摘要或长度不符 → 删除本次 `.incoming`，返回 **`30004`**，客户端只重传该片；
- **不覆盖旧分片**：旧片可能是完好的，避免坏重传破坏已有数据；
- 合并时逐片复算 SHA-256（与整文件摘要共用一次磁盘读），发现落盘后损坏的分片只删坏片并返回 **`30005`**，客户端拉 `/status` 对齐后最多自愈补传 2 轮。

### 12. 合并与状态查询都以磁盘对账
`GET /api/file/{id}/status` 返回 `listChunksOnDisk()` 的磁盘扫描结果，而非查 `file_chunk` 表。暂停、刷新、坏片补传前客户端据此对齐，避免表里有但磁盘已丢失的分片在合并时才报错。

### 13. Range 下载：断点续传不只覆盖上传
`GET /api/file/{id}/download` 支持：
- **单段 Range**：返回 `206` + `Content-Range` + `Accept-Ranges: bytes` + `ETag`（内容哈希），使用 `FileChannel.position()` 直接跳转，不从头空读；
- **多段 Range**：返回 `206` + `multipart/byteranges`，发送前精确计算 `Content-Length`，上限 8 段、总计 64MB，超限或语法非法明确返回 `416`（不静默降级为 200）；
- 流式拼接并由 `BoundedInputStream` 限制读取边界，异常时确保关闭已打开的流。

### 14. 过期任务清理：以 `update_time` 为判据、带条件删除
`@Scheduled` 每 10 分钟清理超时未活跃的上传任务（`status = 0`）及孤儿 `.merging` / `.part.incoming` / 分片目录：
- 用 `update_time` 而非 `create_time`：大文件传数小时只要分片在写入，`touchUploading` 和 `init` 续传都会刷新活跃时间；
- 用带时间条件的 `DELETE FROM file_info WHERE id = #{id} AND status = 0 AND update_time < ...` 防止查询与加锁间隙误删刚复活的任务；迟到分片若发现 `touchUploading` 影响 0 行则回滚本次写入。

### 15. 按文件和内容加读写锁（与事务边界）
- 单实例通过 `FileLockRegistry` 按 key 加读写锁（最后一个持有者/等待者退出后自动回收锁），集群模式（`file-hub.cluster.enabled=true`）无缝切换为 Redisson `RReadWriteLock`（watchdog 自动续期；Redis 不可用时抛 `20008` fail-closed，绝不静默降级为本地锁）：
  - 分片上传持读锁（同文件多片并发不互斥）；
  - 合并 / 删除 / 清理持写锁；
  - 秒传插入 / 删除最后引用 / 合并去重共用同一把内容锁；
  - 孤儿成品 GC 与去重复用通过 `gc:physical` 锁互斥，固定锁顺序为 `file/content → gc`。
- **不在锁内叠加 `@Transactional`**：Spring 事务提交在方法返回之后，锁释放时若事务未提交会导致下一线程读到旧状态。因此关键方法去除方法级事务，让 mapper 调用立即提交，并发原子性由条件 SQL 兜底；合并返回 `30005` 删坏片时也不会出现「DB 回滚恢复行但磁盘已删片」的不一致。

### 16. 前端增量 SHA-256
浏览器 `crypto.subtle.digest()` 需把整文件一次性读入 `ArrayBuffer`（2GB 文件占用 2GB 内存）。因此整文件哈希使用 `web/src/lib/sha256.js` 增量实现并在 Web Worker 中每次喂 4MB（已用 Node `crypto` 覆盖 12 组 padding 边界校验）；5MB 单片哈希则直接使用硬件加速的 WebCrypto。

### 17. 「记录在、文件没了」按错误处理与孤儿成品回收
- 每次复用已完成记录（秒传、`complete` 重入、下载）前均调用 `isStorageIntact` 校验物理文件存在且大小一致：坏记录跳过不复用，下载/重入明确返回 `20006 / 20007`，并保留记录供人工或管理员扫描排查。
- 反向孤儿成品（磁盘存在但无 `status = 1` 记录引用）需超过 `orphan-file-grace-hours`（默认 7 天）才回收，删除前加写锁并二次复核引用计数为 0，避免配置指错库或库瞬断误删有效文件。

---

## 二、数据库索引与检索设计

```sql
-- 秒传查询 (file_hash, file_size, status) 联合索引
KEY idx_hash_size_status (file_hash, file_size, status)
-- 删除时按 storage_path 统计引用计数
KEY idx_storage_path (storage_path)
-- 定时清理过期上传任务
KEY idx_status_update (status, update_time)
-- 列表按状态过滤 + id 倒序分页
KEY idx_status_id (status, id)
-- 分片幂等唯一键
UNIQUE KEY uk_file_chunk (file_id, chunk_index)
-- 分享：token 为定位符（ascii_bin 大小写敏感），4 位提取码仅存 BCrypt/HMAC 摘要
UNIQUE KEY uk_share_token (share_token)
KEY idx_share_owner (owner_id, id)
KEY idx_share_file (file_id)
KEY idx_share_status_expires (status, expires_at)
KEY idx_share_update_time (update_time)
KEY idx_share_expires (expires_at)
```

### 文件名全文索引（MySQL 8 ngram）
`file_info.file_name` 建有 `FULLTEXT KEY ft_file_name (file_name) WITH PARSER ngram`：

| 搜索词特征 | 查询路径 |
|---|---|
| 64 位十六进制 | `file_hash = ?` 精确匹配 |
| 纯中文 ≥ 2 字 | `MATCH(file_name) AGAINST('"..."' IN BOOLEAN MODE)` 短语匹配（避开自然语言模式单行 IDF=0 归零与英文停用词误伤） |
| 英文 / 混合 / 单字 / 短前缀（或桌面版 H2） | `LOWER(file_name / file_hash / file_id) LIKE '%...%' ESCAPE '!'` |

---

## 三、鉴权、分享、完整性与集群设计要点

### 多用户与会话
- **不透明 Token（非 JWT）**：签发 32 字节 Base64URL 随机串，库中仅存 SHA-256 哈希，支持服务端即时撤销、7 天过期；修改密码或禁用账号立即吊销既有会话。
- **单端互踢（`file-hub.auth.single-session=true`）**：登录时在事务内对账号行加 `FOR UPDATE` 锁，先签发新 Token 再调用 `revokeOthersForUser` 吊销其他设备会话，避免并发双登录竞态。
- **账号级隔离与全局物理去重**：`file_info.owner_id` 隔离逻辑视图，访问他人 `fileId` 统一返回 `10005`；跨用户秒传时新建归属当前用户的记录，共享底层物理文件。
- **短期下载票据**：浏览器无法在 `<a href>` 带 Bearer 头，先换 5 分钟绑定 `file + user` 的下载票据；`Authorization` 头仍供脚本与 WebDAV 使用。

### 提取码分享与联机门禁
- 链接格式 `index.html#/s/<43 位随机 token>`，4 位提取码剔除 `0/O/1/I`，可选 `requireCode=false` 免密与 `maxDownloads` 限次；可选 `FILE_HUB_SHARE_PEPPER` 对提取码做 `HMAC-SHA256` 再 BCrypt，防拖库后离线穷举 4 位空间。
- 防爆破：单分享连续输错 10 次锁 15 分钟（所有者重置提取码可立即解锁）；匿名提取接口同时受 `IP + token` 与单 IP 总闸限流。
- **联机强制登录（`file-hub.share.require-auth=true`）**：`/api/public/share/*` 要求登录；校验通过后额外下发绑定当前登录会话摘要的 `FileHubShareSession`（`HttpOnly; Secure; SameSite=Strict`）Cookie，下载/预览票据必须与该会话 Cookie 匹配且会话仍活跃，被单端互踢下线后已领票据同步失效。
- 业务错误码：`42001` 不存在/已取消、`42002` 已过期、`42003` 提取码错、`42004` 已锁定、`42005` 文件失效、`42006` 格式错、`42007` 非所有者、`42008` 分享数超限、`42009` 次数耗尽。

### 管理员完整性扫描与集群限流
- `/api/admin/integrity/scan` 按 `storage_path` 缓存扫描结论（秒传共享文件只读一次），支持浅扫（存在+大小）与深扫（流式复算 SHA-256）；`/repair` 删除前二次复检，仍严格遵守物理引用计数。
- 集群限流使用 Redis Lua 原子执行 `INCR` + `PEXPIRE`，Redis 故障返回 `503 / 50003`（fail-closed）；`trust-forwarded-headers` 默认关闭，仅在可信反代（如绑定 `127.0.0.1` 的 Tailscale Funnel）后开启。

### 桌面版与联机客户端隔离经验
- Windows 桌面单机版将数据目录固定为 `%LOCALAPPDATA%\FileHubData`，与 MSI 安装目录 `%LOCALAPPDATA%\FileHub` 分离（早期版本同名导致卸载误删用户文件，已在 v1.0.0 冒烟阶段修复）。
- 轻量联机版客户端（`FileHubShell.cs` + `ONLINE_CLIENT` 编译宏）使用独立数据目录 `%LOCALAPPDATA%\FileHubClient`、独立单实例互斥量与独立 MSI `UpgradeCode`，禁用远程网页 `WebMessage` 本地目录桥接，与单机桌面版完全互不干扰。
- `scripts/build-client.sh` 生成的联机版安装包与 `SHA256SUMS` 汇总在 `build/client/public/`，Compose 只读挂载到 `/opt/filehub-public/downloads`，由 `/download.html` 探测 `/downloads/*` 自动展示对应入口与校验值；若重新打包新地址，外壳会比较随包 `server.url` 与本机覆盖配置的修改时间，使新包生效。

---

## 四、已知不足（保持诚实边界）

- **老浏览器哈希回退**：整文件 SHA-256 在 Web Worker 运行；不支持 Worker 时会回退主线程。刷新页面后浏览器无法保留原 `File` 对象，需重新选择原文件/原文件夹并重新核对 SHA-256 后按服务端磁盘分片续传（持久化摘要仅关联断点记录，不直接用于秒传）。
- **多实例共享存储与 Redis 单点**：多实例 `local` 模式要求共享盘支持原子 rename 与 mtime 一致；`s3` 模式下成品直写对象存储但分片暂存仍需本地/共享临时盘；Redis 目前为单点未配 Sentinel/Cluster，故障时 fail-closed 明确报错。
- **Token 存 `localStorage`**：配合全站 CSP（`default-src 'self'` 仅在 `/download.html` 放开 `connect-src 'self' https://api.github.com` 拉取公开 Release 元数据）、`X-Content-Type-Options: nosniff`、`Referrer-Policy: no-referrer` 与 SVG `sandbox` 降低风险；更高敏场景建议改为 `HttpOnly Cookie + CSRF`。
- **认证与限流范围**：尚无邮箱验证、找回密码、OAuth/2FA；限流为固定窗口而非滑动窗口/令牌桶。
- **历史数据可见性**：`owner_id IS NULL` 的历史文件仅 ADMIN 可见，属迁移兼容策略；团队协作通过「分享 + 转存」或「团队知识库」实现。
- **多段 Range 与全文索引限制**：多段 Range 上限 8 段 / 64MB 且统一 `application/octet-stream`；MySQL ngram 对单字关键词回退 `LIKE`，`MATCH OR LIKE` 在极泛关键词下优化器可能不走全文索引。
- **观测性与测试覆盖边界**：Micrometer 指标存进程内存、Tracing 仅本地 MDC（未接外置 Prometheus/Zipkin）；Playwright CI 仅跑 Chromium；Docker CI 仅验 Linux x86_64；E2E 坏片自愈用例需与服务端同机改磁盘分片。
- **清理与长暂停冲突**：暂停超过 `upload-expire-minutes`（默认 24 小时）的任务分片会被回收，恢复时需重新上传。

---

## 五、我需要能回答的追问

1. **为什么分片大小选 5MB？调大调小各有什么影响？**
   调小会放大 HTTP 请求数与 `file_chunk` 行数；调大会增加单片失败重传代价、内存与超时风险。5MB 是常见折中（同时兼容 Cloudflare 等单请求大小受限的代理）。
2. **为什么不用 WebCrypto 算整文件 SHA-256？**
   `crypto.subtle.digest()` 需整文件装入单个 `ArrayBuffer`（2GB 吃 2GB 内存）。自研增量 `Sha256` 每次只喂 4MB，5MB 分片再交给 WebCrypto 硬件加速。
3. **两个用户同时传同一个文件会怎样？**
   都错过秒传预检各自上传；先合并者写入物理成品，后合并者拿内容锁查到同内容成品后删除临时文件并复用对方路径，逻辑记录按 `owner_id` 各自独立。
4. **合并到一半服务挂了会怎样？**
   DB 仍为 `status = 0`，磁盘分片完好；重新 `init` 复用任务返回已传分片，补齐后再合并；成品通过最后一步 `ATOMIC_MOVE` 落盘，不会产生半成品。
5. **为什么判缺片要扫磁盘而不是查表？**
   数据库只是索引、磁盘才是事实（见取舍 2、12）。
6. **`StorageBackend` 换成 OSS/S3 要改哪些地方？**
   只加实现类与 Bean 装配，业务层不动（项目已实现 `S3StorageBackend`）；需注意对象存储无真目录且大文件走 Multipart Upload + 异常 `abort`。
7. **用 MD5 行不行？**
   不行，MD5 已有实用碰撞攻击，不能作为全局内容去重判据（见取舍 6）。
8. **分片传完了，合并时才发现某一片坏了怎么办？**
   合并时逐片复算 SHA-256，仅删坏片及对应 `file_chunk` 行并返回 `30005`；前端拉 `/status` 对齐后只补坏片，最多自愈 2 轮（见取舍 11）。
9. **分片重传校验失败为什么不覆盖旧分片？**
   旧分片可能完好，坏的是本次传输字节；删掉 `.incoming` 即可，不破坏已有正确分片。
10. **断点续传状态以数据库还是磁盘为准？**
    磁盘；`/status` 与合并前缺片检查均扫描磁盘分片目录。
11. **为什么用不透明 Token 而不是 JWT？**
    JWT 主动撤销（登出、改密、禁用、单端互踢）仍需服务端状态/黑名单；已有 MySQL 时直接存 Token 的 SHA-256 哈希语义最直接、可即时撤销。
12. **两个用户秒传同一文件会不会串号？**
    不会。`check` 仅查当前用户可见记录；`init` 命中物理去重时会新建归属当前用户的 DONE 记录和独立 `fileId`，物理共享、逻辑隔离。
13. **浏览器下载如何带鉴权？**
    先换 5 分钟绑定 `file + user` 的下载票据再拼 `?ticket=`；分享强制登录模式下还绑定当前会话的 `HttpOnly; Secure` Cookie。脚本与 WebDAV 直接用 `Authorization` 头。
14. **线上反馈「上传卡住了」怎么定位？**
    ① 拿响应头 `X-Request-Id` 在日志（或 JSON 日志的 `traceId`）定位单次请求；② 查 `/actuator/health` 确认 `storage` 目录可写及集群 Redis 连通；③ 看 Prometheus 指标 `filehub_upload_merge_failed{code}`、`filehub_upload_merge_duration`、`filehub_rate_limit_rejected{scope}` 区分坏片、合并慢还是限流。
