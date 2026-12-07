import asyncio
from contextlib import asynccontextmanager
from collections.abc import AsyncIterator
import hashlib
import json
import logging
from typing import Any
import zipfile
import httpx

from .chunker import ChunkItem, split_segments
from .clients.filehub import FileHubClient
from .clients.llm import LlmClient, uses_models
from .config import Settings
from .errors import IngestQueueFullError, PermanentIngestError
from .models import RagEventItem
from .parsers import detect_parser_type, parse_document_async
from .store.sqlite_store import CURRENT_BINDING_AUDIT_VERSION, SqliteStore
from .store.vector_store import VectorStore

logger = logging.getLogger(__name__)

QUEUE_MAXSIZE = 2000


def _is_permanent_error(exc: Exception) -> bool:
    if isinstance(exc, (PermanentIngestError, ValueError, zipfile.BadZipFile, UnicodeError)):
        return True
    if isinstance(exc, httpx.HTTPStatusError) and exc.response is not None:
        if exc.response.status_code in (400, 404, 410, 413, 415, 422):
            return True
    return False


def _is_global_connectivity_error(exc: Exception) -> bool:
    return isinstance(exc, (httpx.ConnectError, httpx.ConnectTimeout, httpx.NetworkError))


class IngestService:
    def __init__(
        self,
        settings: Settings,
        sqlite_store: SqliteStore,
        vector_store: VectorStore,
        filehub_client: FileHubClient,
        llm_client: LlmClient,
        http_client: httpx.AsyncClient | None = None,
    ) -> None:
        self.settings = settings
        self.sqlite = sqlite_store
        self.vectors = vector_store
        self.filehub = filehub_client
        self.llm = llm_client
        self._http_client = http_client
        self._queue: asyncio.Queue[RagEventItem] = asyncio.Queue(maxsize=QUEUE_MAXSIZE)
        # 短临界区锁：仅保护状态核验、索引写入与游标推进，严禁跨越整批拉取或网络/解析 I/O 持有
        self._process_lock = asyncio.Lock()
        self._pull_lock = asyncio.Lock()
        self._report_lock = asyncio.Lock()
        self.sqlite.use_embedding_model(self.llm.embedding_index)
        self._binding_locks: dict[tuple[str, str], asyncio.Lock] = {}
        self._binding_lock_waiters: dict[tuple[str, str], int] = {}
        self._event_failures: dict[int, int] = {}

    @asynccontextmanager
    async def _binding_scope(self, kb_id: str, file_id: str | None) -> AsyncIterator[None]:
        key = (kb_id, file_id or "__kb__")
        lock = self._binding_locks.get(key)
        if lock is None:
            lock = asyncio.Lock()
            self._binding_locks[key] = lock
        self._binding_lock_waiters[key] = self._binding_lock_waiters.get(key, 0) + 1
        try:
            async with lock:
                yield
        finally:
            remaining = self._binding_lock_waiters.get(key, 1) - 1
            if remaining <= 0:
                self._binding_lock_waiters.pop(key, None)
                self._binding_locks.pop(key, None)
            else:
                self._binding_lock_waiters[key] = remaining

    async def enqueue_events(self, events: list[RagEventItem]) -> int:
        if self._queue.maxsize > 0 and self._queue.qsize() + len(events) > self._queue.maxsize:
            raise IngestQueueFullError(
                f"RAG 事件队列容量不足 (current={self._queue.qsize()}, incoming={len(events)}, max={self._queue.maxsize})"
            )
        count = 0
        for ev in events:
            try:
                self._queue.put_nowait(ev)
            except asyncio.QueueFull as exc:
                raise IngestQueueFullError("RAG 事件队列已满，请稍后重试") from exc
            count += 1
        return count

    async def process_event(self, ev: RagEventItem) -> str:
        return await self._process_event(ev, advance_mode="contiguous")

    def _advance_cursor_locked(self, event_id: int | None, advance_mode: str) -> None:
        if not event_id:
            return
        if advance_mode == "authoritative":
            self.sqlite.set_last_event_id(event_id)
        elif advance_mode == "contiguous" and event_id == self.sqlite.get_last_event_id() + 1:
            self.sqlite.set_last_event_id(event_id)

    async def _process_event(self, ev: RagEventItem, *, advance_mode: str) -> str:
        async with self._binding_scope(ev.kbId, ev.fileId):
            try:
                if ev.eventType == "KB_DELETED":
                    async with self._process_lock:
                        if ev.id and ev.id <= self.sqlite.get_kb_deleted_version(ev.kbId):
                            status = "STALE"
                        else:
                            self.sqlite.delete_kb(ev.kbId)
                            await self.vectors.delete_kb(ev.kbId)
                            if ev.id:
                                self.sqlite.record_kb_deleted_version(ev.kbId, ev.id)
                            status = "KB_DELETED"
                elif ev.eventType == "BINDING_REMOVE":
                    status = "REMOVED"
                    if ev.fileId:
                        event_version = ev.id or 0
                        async with self._process_lock:
                            current_version, _ = self.sqlite.get_binding_effective_version(ev.kbId, ev.fileId)
                            if event_version and event_version <= current_version:
                                status = "STALE"
                            else:
                                await self._remove_binding(ev.kbId, ev.fileId, event_version)
                elif ev.eventType == "BINDING_UPSERT":
                    status = await self._ingest_upsert(ev)
                else:
                    status = "IGNORED"
            except Exception as exc:
                is_removal = ev.eventType in ("BINDING_REMOVE", "KB_DELETED")
                permanent = (not is_removal) and _is_permanent_error(exc)
                if ev.fileId and ev.fileHash:
                    await self._safe_report(ev.kbId, ev.fileId, ev.fileHash, "FAILED", 0, str(exc)[:450])

                if permanent:
                    logger.error(
                        "永久性处理 RAG 事件失败，跳过并推进游标 eventId=%s type=%s kb=%s file=%s: %s",
                        ev.id,
                        ev.eventType,
                        ev.kbId,
                        ev.fileId,
                        exc,
                    )
                    if ev.id is not None:
                        self._event_failures.pop(ev.id, None)
                    async with self._process_lock:
                        self._advance_cursor_locked(ev.id, advance_mode)
                    return "FAILED_PERMANENT"

                logger.exception(
                    "处理 RAG 事件失败（临时故障） eventId=%s type=%s kb=%s file=%s",
                    ev.id,
                    ev.eventType,
                    ev.kbId,
                    ev.fileId,
                )
                if ev.id is not None and not is_removal:
                    max_retries = max(1, int(getattr(self.settings, "max_event_retries", 5)))
                    attempts = self._event_failures.get(ev.id, 0) + 1
                    self._event_failures[ev.id] = attempts
                    if attempts >= max_retries:
                        logger.error(
                            "RAG 事件连续失败达上限 (%d/%d)，自动跳过并推进游标 eventId=%s type=%s kb=%s file=%s",
                            attempts,
                            max_retries,
                            ev.id,
                            ev.eventType,
                            ev.kbId,
                            ev.fileId,
                        )
                        self._event_failures.pop(ev.id, None)
                        async with self._process_lock:
                            self._advance_cursor_locked(ev.id, advance_mode)
                        return "FAILED_PERMANENT"
                return "FAILED"

            if ev.id is not None:
                self._event_failures.pop(ev.id, None)
            async with self._process_lock:
                self._advance_cursor_locked(ev.id, advance_mode)
            return status

    async def _process_event_locked(self, ev: RagEventItem, *, advance_mode: str) -> str:
        """兼容方法名：委托至按绑定隔离粒度的事件处理流程。"""
        return await self._process_event(ev, advance_mode=advance_mode)

    async def _remove_binding(self, kb_id: str, file_id: str, event_version: int,
                              skipped_hash: str | None = None) -> None:
        self.sqlite.delete_binding(kb_id, file_id)
        await self.vectors.delete_binding(kb_id, file_id)
        with self.sqlite.transaction():
            self.sqlite.record_binding_version(kb_id, file_id, event_version, is_deleted=True)
            if skipped_hash is not None:
                report_id = self.sqlite.queue_index_status(
                    kb_id, file_id, skipped_hash, "SKIPPED", 0, "未提取到有效文本内容"
                )
        if skipped_hash is not None:
            await self._deliver_status(report_id)

    async def _safe_delete_binding_vectors(self, kb_id: str, file_id: str) -> None:
        try:
            await self.vectors.delete_binding(kb_id, file_id)
        except Exception as exc:
            logger.warning("清理旧版向量残留失败 kb=%s file=%s: %s", kb_id, file_id, exc)

    @uses_models
    async def _ingest_upsert(self, ev: RagEventItem) -> str:
        payload = ev.payload or {}
        file_id = ev.fileId or payload.get("fileId")
        file_hash = (ev.fileHash or payload.get("fileHash") or "").strip().lower()
        file_name = payload.get("fileName") or ""
        relative_path = payload.get("relativePath") or ""
        if not file_id or not file_hash:
            return "SKIPPED"

        event_version = ev.id or 0
        if event_version > 0:
            eff_ver, _ = self.sqlite.get_binding_effective_version(ev.kbId, file_id)
            if event_version <= eff_ver:
                logger.info(
                    "丢弃已过期的绑定事件 kb=%s file=%s eventId=%s currentVersion=%s",
                    ev.kbId,
                    file_id,
                    event_version,
                    eff_ver,
                )
                return "STALE"

        # 推送与补拉都可能晚于解绑。只有 Java 确认的当前绑定才能发布到检索索引。
        state = await self.filehub.get_binding_state(ev.kbId, file_id)
        if not state["active"]:
            async with self._process_lock:
                if event_version > 0:
                    eff_ver, _ = self.sqlite.get_binding_effective_version(ev.kbId, file_id)
                    if event_version <= eff_ver:
                        return "STALE"
                await self._remove_binding(ev.kbId, file_id, event_version)
            return "REMOVED"
        if state["fileHash"].strip().lower() != file_hash:
            return "STALE"

        parser_type = detect_parser_type(file_name)
        chunk_size = self.settings.chunk_size
        chunk_overlap = self.settings.chunk_overlap

        # 1. 内容切片缓存命中时跳过下载和解析（按 parser_version + parser_type + chunk 参数隔离）
        chunks: list[ChunkItem] | None = self.sqlite.get_cached_chunks(
            file_hash,
            self.settings.parser_version,
            parser_type=parser_type,
            chunk_size=chunk_size,
            chunk_overlap=chunk_overlap,
        )
        if chunks is None:
            raw = await self.filehub.download_file(file_id)
            actual_hash = hashlib.sha256(raw).hexdigest().lower()
            if actual_hash != file_hash:
                logger.warning(
                    "丢弃过期索引事件：下载内容哈希与事件不一致 kb=%s file=%s expected=%s actual=%s",
                    ev.kbId,
                    file_id,
                    file_hash,
                    actual_hash,
                )
                return "STALE"
            await self._safe_report(ev.kbId, file_id, file_hash, "INDEXING", 0, None)
            segments = await parse_document_async(
                raw,
                file_name,
                "" if self.llm.private_mode else self.settings.external_parser_url,
                http_client=self._http_client,
            )
            chunks = await asyncio.to_thread(
                split_segments,
                segments,
                chunk_size=chunk_size,
                chunk_overlap=chunk_overlap,
            )
            # 解析为空绝不写入缓存，防止外部 OCR 临时异常导致该哈希永久污染
            if chunks:
                self.sqlite.put_cached_chunks(
                    file_hash,
                    self.settings.parser_version,
                    chunks,
                    parser_type=parser_type,
                    chunk_size=chunk_size,
                    chunk_overlap=chunk_overlap,
                )
        else:
            await self._safe_report(ev.kbId, file_id, file_hash, "INDEXING", 0, None)

        if not chunks:
            async with self._process_lock:
                if event_version > 0:
                    eff_ver, _ = self.sqlite.get_binding_effective_version(ev.kbId, file_id)
                    if event_version <= eff_ver:
                        return "STALE"
                await self._remove_binding(ev.kbId, file_id, event_version, skipped_hash=file_hash)
            return "SKIPPED"

        # 2. 在锁外提前计算/读取向量（命中缓存则零 API 调用），避免持锁等待外部 Embedding I/O
        model = self.llm.embedding_index
        vectors: list[list[float]] | None = None
        embed_error: str | None = None
        try:
            vectors = self.sqlite.get_cached_vectors(
                file_hash,
                model,
                self.settings.parser_version,
                parser_type=parser_type,
                chunk_size=chunk_size,
                chunk_overlap=chunk_overlap,
            )
            if vectors is None or len(vectors) != len(chunks):
                if self.llm.embedding_configured():
                    vectors = await self.llm.embed_texts([c.content for c in chunks])
                    self.sqlite.put_cached_vectors(
                        file_hash,
                        model,
                        self.settings.parser_version,
                        vectors,
                        parser_type=parser_type,
                        chunk_size=chunk_size,
                        chunk_overlap=chunk_overlap,
                    )
                else:
                    vectors = None
        except Exception as exc:
            logger.warning("向量化失败，降级为 FTS_ONLY fileId=%s: %s", file_id, exc)
            embed_error = str(exc)
            vectors = None

        # 3. 仅在最终状态核验与索引提交阶段持有短锁
        async with self._process_lock:
            if event_version > 0:
                eff_ver, _ = self.sqlite.get_binding_effective_version(ev.kbId, file_id)
                if event_version <= eff_ver:
                    return "STALE"

            report_id = self.sqlite.replace_binding_fts(
                ev.kbId,
                file_id,
                file_hash,
                file_name,
                relative_path,
                chunks,
                vector_ready=False,
                event_version=event_version,
                parser_version=self.settings.parser_version,
                binding_audit_version=CURRENT_BINDING_AUDIT_VERSION,
                status_message=(f"全文检索已就绪，向量化待恢复补建：{embed_error[:200]}" if embed_error
                                else "已启用全文检索，向量待就绪"),
            )

            if vectors is not None and len(vectors) == len(chunks):
                try:
                    await self.vectors.upsert_binding(
                        ev.kbId,
                        file_id,
                        file_hash,
                        file_name,
                        relative_path,
                        chunks,
                        vectors,
                        model,
                        parser_version=self.settings.parser_version,
                    )
                    await self._report_vectors_ready(ev.kbId, file_id, file_hash, event_version, len(chunks))
                    return "READY"
                except Exception as exc:
                    logger.warning("向量写入失败，降级为 FTS_ONLY fileId=%s: %s", file_id, exc)
                    report_id = self.sqlite.queue_index_status(
                        ev.kbId, file_id, file_hash, "FTS_ONLY", len(chunks), str(exc)[:200]
                    )

            # 降级为 FTS_ONLY 时同步清理旧版残留向量，避免旧内容挤占 Top-K 召回
            await self._safe_delete_binding_vectors(ev.kbId, file_id)

        await self._deliver_status(report_id)
        return "FTS_ONLY"

    @uses_models
    async def backfill_pending_vectors(self, limit: int = 10) -> int:
        if not self.llm.embedding_configured():
            return 0
        async with self._process_lock:
            pending = self.sqlite.list_pending_vector_bindings(
                limit=limit,
                parser_version=self.settings.parser_version,
                min_binding_audit_version=CURRENT_BINDING_AUDIT_VERSION,
            )
            snapshots: list[tuple[dict[str, Any], list[ChunkItem]]] = []
            for item in pending:
                chunks = self.sqlite.get_binding_chunks(item["kb_id"], item["file_id"])
                if chunks:
                    snapshots.append((item, chunks))

        upgraded = 0
        model = self.llm.embedding_index
        chunk_size = self.settings.chunk_size
        chunk_overlap = self.settings.chunk_overlap
        for item, chunks in snapshots:
            kb_id = item["kb_id"]
            file_id = item["file_id"]
            file_hash = item["file_hash"]
            file_name = item["file_name"] or ""
            event_version = int(item.get("event_version") or 0)
            parser_type = detect_parser_type(file_name)
            try:
                vectors = self.sqlite.get_cached_vectors(
                    file_hash,
                    model,
                    self.settings.parser_version,
                    parser_type=parser_type,
                    chunk_size=chunk_size,
                    chunk_overlap=chunk_overlap,
                )
                if vectors is None or len(vectors) != len(chunks):
                    vectors = await self.llm.embed_texts([c.content for c in chunks])
                    self.sqlite.put_cached_vectors(
                        file_hash,
                        model,
                        self.settings.parser_version,
                        vectors,
                        parser_type=parser_type,
                        chunk_size=chunk_size,
                        chunk_overlap=chunk_overlap,
                    )
            except Exception as exc:
                attempts = self.sqlite.record_backfill_failure(kb_id, file_id, str(exc))
                logger.warning(
                    "向量补建失败，已退避重试 kb=%s file=%s attempts=%s: %s",
                    kb_id,
                    file_id,
                    attempts,
                    exc,
                )
                if _is_global_connectivity_error(exc):
                    break
                continue

            async with self._process_lock:
                if not self.sqlite.is_binding_current(
                    kb_id, file_id, file_hash, event_version, require_pending_vector=True
                ):
                    logger.info(
                        "跳过过期向量补建：绑定在等待 Embedding 期间已变更或解绑 kb=%s file=%s",
                        kb_id,
                        file_id,
                    )
                    continue
                try:
                    await self.vectors.upsert_binding(
                        kb_id,
                        file_id,
                        file_hash,
                        file_name,
                        item["relative_path"],
                        chunks,
                        vectors,
                        model,
                        parser_version=self.settings.parser_version,
                    )
                    await self._report_vectors_ready(kb_id, file_id, file_hash, event_version, len(chunks))
                    upgraded += 1
                except Exception as exc:
                    attempts = self.sqlite.record_backfill_failure(kb_id, file_id, str(exc))
                    logger.warning(
                        "向量补建写入失败，已退避重试 kb=%s file=%s attempts=%s: %s",
                        kb_id,
                        file_id,
                        attempts,
                        exc,
                    )
                    if _is_global_connectivity_error(exc):
                        break
                    continue
        return upgraded

    @uses_models
    async def rebuild_outdated_bindings(self, limit: int = 10) -> int:
        async with self._process_lock:
            outdated = self.sqlite.list_outdated_parser_bindings(
                self.settings.parser_version,
                limit=limit,
                required_audit_version=CURRENT_BINDING_AUDIT_VERSION,
            )
        if not outdated:
            return 0

        rebuilt = 0
        model = self.llm.embedding_index
        chunk_size = self.settings.chunk_size
        chunk_overlap = self.settings.chunk_overlap
        for item in outdated:
            kb_id = item["kb_id"]
            file_id = item["file_id"]
            file_hash = (item["file_hash"] or "").strip().lower()
            file_name = item["file_name"] or ""
            relative_path = item["relative_path"] or ""
            event_version = int(item.get("event_version") or 0)
            if not file_id or not file_hash:
                continue

            try:
                # 1. 先向 Java 端复核绑定是否仍然有效，避免将已漏掉解绑通知的残留记录重新建索引
                state = await self.filehub.get_binding_state(kb_id, file_id)
                if state.get("active") is False:
                    async with self._process_lock:
                        if not self.sqlite.is_binding_current(
                            kb_id, file_id, file_hash, event_version, require_pending_vector=False
                        ):
                            continue
                        await self.vectors.delete_binding(kb_id, file_id)
                        self.sqlite.delete_binding(kb_id, file_id)
                    rebuilt += 1
                    continue

                target_hash = (state.get("fileHash") or file_hash).strip().lower()
                target_name = state.get("fileName") or file_name
                target_path = (
                    state.get("relativePath")
                    if state.get("relativePath") is not None
                    else relative_path
                )
                parser_type = detect_parser_type(target_name)

                chunks = self.sqlite.get_cached_chunks(
                    target_hash,
                    self.settings.parser_version,
                    parser_type=parser_type,
                    chunk_size=chunk_size,
                    chunk_overlap=chunk_overlap,
                )
                if chunks is None:
                    raw = await self.filehub.download_file(file_id)
                    actual_hash = hashlib.sha256(raw).hexdigest().lower()
                    if actual_hash != target_hash:
                        raise ValueError(
                            f"原文件哈希不匹配 expected={target_hash} actual={actual_hash}"
                        )
                    segments = await parse_document_async(
                        raw,
                        target_name,
                        "" if self.llm.private_mode else self.settings.external_parser_url,
                        http_client=self._http_client,
                    )
                    chunks = await asyncio.to_thread(
                        split_segments,
                        segments,
                        chunk_size=chunk_size,
                        chunk_overlap=chunk_overlap,
                    )
                    if chunks:
                        self.sqlite.put_cached_chunks(
                            target_hash,
                            self.settings.parser_version,
                            chunks,
                            parser_type=parser_type,
                            chunk_size=chunk_size,
                            chunk_overlap=chunk_overlap,
                        )

                vectors: list[list[float]] | None = None
                if chunks and self.llm.embedding_configured():
                    try:
                        vectors = self.sqlite.get_cached_vectors(
                            target_hash,
                            model,
                            self.settings.parser_version,
                            parser_type=parser_type,
                            chunk_size=chunk_size,
                            chunk_overlap=chunk_overlap,
                        )
                        if vectors is None or len(vectors) != len(chunks):
                            vectors = await self.llm.embed_texts([c.content for c in chunks])
                            self.sqlite.put_cached_vectors(
                                target_hash,
                                model,
                                self.settings.parser_version,
                                vectors,
                                parser_type=parser_type,
                                chunk_size=chunk_size,
                                chunk_overlap=chunk_overlap,
                            )
                    except Exception as exc:
                        logger.warning("重建索引向量化失败，降级重建全文索引 fileId=%s: %s", file_id, exc)
                        vectors = None

                async with self._process_lock:
                    if not self.sqlite.is_binding_current(
                        kb_id, file_id, file_hash, event_version, require_pending_vector=False
                    ):
                        continue
                    if not chunks:
                        await self.vectors.delete_binding(kb_id, file_id)
                        with self.sqlite.transaction():
                            self.sqlite.delete_binding(kb_id, file_id)
                            report_id = self.sqlite.queue_index_status(
                                kb_id, file_id, target_hash, "SKIPPED", 0, "未提取到有效文本内容"
                            )
                    elif vectors is not None and len(vectors) == len(chunks):
                        await self.vectors.upsert_binding(
                            kb_id,
                            file_id,
                            target_hash,
                            target_name,
                            target_path,
                            chunks,
                            vectors,
                            model,
                            parser_version=self.settings.parser_version,
                        )
                        report_id = self.sqlite.replace_binding_fts(
                            kb_id,
                            file_id,
                            target_hash,
                            target_name,
                            target_path,
                            chunks,
                            vector_ready=True,
                            event_version=event_version,
                            parser_version=self.settings.parser_version,
                            binding_audit_version=CURRENT_BINDING_AUDIT_VERSION,
                        )
                    else:
                        await self.vectors.delete_binding(kb_id, file_id)
                        report_id = self.sqlite.replace_binding_fts(
                            kb_id,
                            file_id,
                            target_hash,
                            target_name,
                            target_path,
                            chunks,
                            vector_ready=False,
                            event_version=event_version,
                            parser_version=self.settings.parser_version,
                            binding_audit_version=CURRENT_BINDING_AUDIT_VERSION,
                            status_message="已重建全文检索索引，向量待补建",
                        )
                    await self._deliver_status(report_id)
                    rebuilt += 1
            except Exception as exc:
                attempts = self.sqlite.record_rebuild_failure(kb_id, file_id)
                logger.warning(
                    "重建旧版索引失败，已退避重试 kb=%s file=%s attempts=%s: %s",
                    kb_id,
                    file_id,
                    attempts,
                    exc,
                )
                continue
        return rebuilt

    async def pull_missed_events_once(self) -> int:
        if not self.settings.filehub_base_url or not self.settings.rag_internal_secret.strip():
            return 0
        async with self._pull_lock:
            after_id = self.sqlite.get_last_event_id()
            try:
                rows = await self.filehub.pull_events(after_id=after_id, limit=100)
            except Exception as exc:
                logger.debug("拉取 file-hub 增量事件失败：%s", exc)
                return 0
            processed = 0
            current = self.sqlite.get_last_event_id()
            for row in rows:
                raw_payload = row.get("payload")
                if isinstance(raw_payload, str):
                    try:
                        raw_payload = json.loads(raw_payload)
                    except json.JSONDecodeError:
                        raw_payload = {}
                ev = RagEventItem(
                    id=row.get("id"),
                    eventType=row.get("eventType", ""),
                    kbId=row.get("kbId", ""),
                    fileId=row.get("fileId"),
                    fileHash=row.get("fileHash"),
                    payload=raw_payload or {},
                )
                if ev.id is not None and ev.id <= current:
                    continue
                status = await self._process_event(ev, advance_mode="authoritative")
                if status == "FAILED":
                    logger.warning(
                        "补拉事件处理失败（临时故障），暂停推进游标 eventId=%s type=%s kb=%s file=%s",
                        ev.id,
                        ev.eventType,
                        ev.kbId,
                        ev.fileId,
                    )
                    break
                if ev.id is not None:
                    current = max(current, ev.id)
                processed += 1
            return processed

    async def run_queue_worker(self, stop_event: asyncio.Event) -> None:
        while not stop_event.is_set():
            try:
                ev = await asyncio.wait_for(self._queue.get(), timeout=1.0)
            except asyncio.TimeoutError:
                continue
            try:
                await self.process_event(ev)
            except asyncio.CancelledError:
                raise
            except Exception:
                logger.exception(
                    "队列工作协程处理事件异常 type=%s kb=%s file=%s",
                    ev.eventType,
                    ev.kbId,
                    ev.fileId,
                )
            finally:
                self._queue.task_done()

    async def run_sync_loop(self, stop_event: asyncio.Event) -> None:
        while not stop_event.is_set():
            try:
                self.sqlite.purge_obsolete_caches(self.settings.parser_version)
                await self.retry_pending_statuses()
                await self.pull_missed_events_once()
                await self.rebuild_outdated_bindings()
                await self.backfill_pending_vectors()
            except asyncio.CancelledError:
                raise
            except Exception:
                logger.exception("后台同步循环单轮执行异常，将在下个周期重试")
            try:
                await asyncio.wait_for(stop_event.wait(), timeout=self.settings.sync_poll_interval_seconds)
            except asyncio.TimeoutError:
                continue

    async def _safe_report(
        self,
        kb_id: str,
        file_id: str,
        file_hash: str,
        status: str,
        chunk_count: int,
        error_msg: str | None,
    ) -> None:
        report_id = self.sqlite.queue_index_status(kb_id, file_id, file_hash, status, chunk_count, error_msg)
        await self._deliver_status(report_id)

    async def _report_vectors_ready(
        self, kb_id: str, file_id: str, file_hash: str, event_version: int, chunk_count: int
    ) -> None:
        with self.sqlite.transaction():
            if not self.sqlite.mark_vector_ready(kb_id, file_id, file_hash, True, expected_event_version=event_version):
                return
            report_id = self.sqlite.queue_index_status(kb_id, file_id, file_hash, "READY", chunk_count, None)
        await self._deliver_status(report_id)

    async def _deliver_status(self, report_id: int) -> None:
        # 重试与即时发送共用顺序。若期间产生了新的状态，旧 ID 已失效。
        async with self._report_lock:
            report = self.sqlite.get_pending_status(report_id)
            if report is None:
                return
            try:
                await self.filehub.report_index_status(**report)
            except Exception as exc:
                self.sqlite.finish_status_attempt(report_id, delivered=False)
                logger.debug("回传索引状态失败，等待重试 id=%s: %s", report_id, exc)
            else:
                self.sqlite.finish_status_attempt(report_id, delivered=True)

    async def retry_pending_statuses(self, limit: int = 20) -> None:
        for report_id in self.sqlite.pending_status_ids(limit):
            await self._deliver_status(report_id)
