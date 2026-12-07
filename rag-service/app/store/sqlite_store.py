from collections.abc import Iterator
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import re
import sqlite3
import threading
from typing import Any

from ..chunker import ChunkItem

_TOKEN_RE = re.compile(r"[A-Za-z0-9_]+|[\u4e00-\u9fff]+")
CURRENT_BINDING_AUDIT_VERSION = 1


def build_cache_parser_key(
    parser_version: str,
    parser_type: str | None = None,
    chunk_size: int | None = None,
    chunk_overlap: int | None = None,
) -> str:
    """生成复合缓存键：将 parser_version 与解析器类型及切分参数绑定，防止跨扩展名/参数缓存投毒。"""
    if parser_type is None and chunk_size is None and chunk_overlap is None:
        return parser_version
    p_type = (parser_type or "text").strip().lower() or "text"
    c_size = int(chunk_size) if chunk_size is not None else 0
    c_overlap = int(chunk_overlap) if chunk_overlap is not None else 0
    return f"{parser_version}:{p_type}:{c_size}:{c_overlap}"


def to_searchable_text(text: str) -> str:
    """将中英文文本转为适配 SQLite FTS5 的词元串（英文保留词，中文生成 2-gram + 单字兜底）。"""
    tokens: list[str] = []
    for m in _TOKEN_RE.finditer(text or ""):
        seg = m.group(0)
        if seg.isascii():
            tokens.append(seg.lower())
        else:
            if len(seg) == 1:
                tokens.append(seg)
            else:
                for i in range(len(seg) - 1):
                    tokens.append(seg[i : i + 2])
                for ch in seg:
                    tokens.append(ch)
    return " ".join(tokens)


def build_fts_query(query: str, max_terms: int = 24) -> str:
    tokens: list[str] = []
    seen: set[str] = set()
    limit = max(1, int(max_terms))
    for m in _TOKEN_RE.finditer(query or ""):
        if len(tokens) >= limit:
            break
        seg = m.group(0)
        if seg.isascii():
            tok = seg.lower()
            if tok not in seen:
                seen.add(tok)
                tokens.append(f'"{tok}"')
        else:
            if len(seg) == 1:
                if seg not in seen:
                    seen.add(seg)
                    tokens.append(f'"{seg}"')
            else:
                for i in range(len(seg) - 1):
                    bg = seg[i : i + 2]
                    if bg not in seen:
                        seen.add(bg)
                        tokens.append(f'"{bg}"')
                        if len(tokens) >= limit:
                            break
    return " OR ".join(tokens)


class SqliteStore:
    def __init__(self, db_path: str) -> None:
        self.db_path = db_path
        if db_path != ":memory:":
            Path(db_path).parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._tx_depth = 0
        self._conn = sqlite3.connect(db_path, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._init_schema()

    @contextmanager
    def transaction(self) -> Iterator[sqlite3.Connection]:
        """原子事务上下文管理器：正常提交，异常时自动回滚，防止连接事务悬空与元数据/FTS 撕裂。"""
        with self._lock:
            is_outer = self._tx_depth == 0
            self._tx_depth += 1
            try:
                yield self._conn
                if is_outer:
                    self._conn.commit()
            except BaseException:
                if is_outer:
                    self._conn.rollback()
                raise
            finally:
                self._tx_depth -= 1

    _tx = transaction

    def _init_schema(self) -> None:
        with self._lock:
            self._conn.execute("PRAGMA busy_timeout = 5000;")
            self._conn.execute("PRAGMA journal_mode = WAL;")
            self._conn.execute("PRAGMA synchronous = NORMAL;")
            cur = self._conn.cursor()
            cur.executescript(
                """
                PRAGMA busy_timeout = 5000;
                PRAGMA journal_mode = WAL;
                PRAGMA synchronous = NORMAL;
                CREATE TABLE IF NOT EXISTS sync_state (
                    k TEXT PRIMARY KEY,
                    v TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS pending_index_status (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    kb_id TEXT NOT NULL,
                    file_id TEXT NOT NULL,
                    file_hash TEXT NOT NULL,
                    index_status TEXT NOT NULL,
                    chunk_count INTEGER NOT NULL,
                    error_message TEXT,
                    last_attempt_at TEXT NOT NULL DEFAULT '',
                    UNIQUE (kb_id, file_id)
                );
                CREATE TABLE IF NOT EXISTS content_chunks_cache (
                    file_hash TEXT NOT NULL,
                    parser_version TEXT NOT NULL,
                    chunks_json TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    PRIMARY KEY (file_hash, parser_version)
                );
                CREATE TABLE IF NOT EXISTS content_vectors_cache (
                    file_hash TEXT NOT NULL,
                    embedding_model TEXT NOT NULL,
                    parser_version TEXT NOT NULL,
                    vectors_json TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    PRIMARY KEY (file_hash, embedding_model, parser_version)
                );
                CREATE TABLE IF NOT EXISTS binding_meta (
                    kb_id TEXT NOT NULL,
                    file_id TEXT NOT NULL,
                    file_hash TEXT NOT NULL,
                    file_name TEXT NOT NULL,
                    relative_path TEXT NOT NULL DEFAULT '',
                    vector_ready INTEGER NOT NULL DEFAULT 0,
                    event_version INTEGER NOT NULL DEFAULT 0,
                    parser_version TEXT NOT NULL DEFAULT 'v1',
                    binding_audit_version INTEGER NOT NULL DEFAULT 0,
                    rebuild_attempts INTEGER NOT NULL DEFAULT 0,
                    rebuild_next_retry_at TEXT NOT NULL DEFAULT '',
                    backfill_attempts INTEGER NOT NULL DEFAULT 0,
                    backfill_next_retry_at TEXT NOT NULL DEFAULT '',
                    backfill_last_error TEXT NOT NULL DEFAULT '',
                    updated_at TEXT NOT NULL,
                    PRIMARY KEY (kb_id, file_id)
                );
                CREATE TABLE IF NOT EXISTS binding_event_version (
                    kb_id TEXT NOT NULL,
                    file_id TEXT NOT NULL,
                    last_event_id INTEGER NOT NULL DEFAULT 0,
                    is_deleted INTEGER NOT NULL DEFAULT 0,
                    updated_at TEXT NOT NULL,
                    PRIMARY KEY (kb_id, file_id)
                );
                CREATE TABLE IF NOT EXISTS kb_event_version (
                    kb_id TEXT NOT NULL,
                    deleted_event_id INTEGER NOT NULL DEFAULT 0,
                    updated_at TEXT NOT NULL,
                    PRIMARY KEY (kb_id)
                );
                CREATE TABLE IF NOT EXISTS binding_chunks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    kb_id TEXT NOT NULL,
                    file_id TEXT NOT NULL,
                    file_hash TEXT NOT NULL,
                    file_name TEXT NOT NULL,
                    relative_path TEXT NOT NULL DEFAULT '',
                    chunk_index INTEGER NOT NULL,
                    page_no INTEGER,
                    heading_path TEXT NOT NULL DEFAULT '',
                    content TEXT NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_bc_kb_file ON binding_chunks (kb_id, file_id);
                CREATE VIRTUAL TABLE IF NOT EXISTS fts_chunks USING fts5(
                    kb_id UNINDEXED,
                    file_id UNINDEXED,
                    chunk_index UNINDEXED,
                    bigram_text
                );
                CREATE TABLE IF NOT EXISTS local_vectors (
                    kb_id TEXT NOT NULL,
                    file_id TEXT NOT NULL,
                    chunk_index INTEGER NOT NULL,
                    embedding_model TEXT NOT NULL,
                    file_hash TEXT NOT NULL,
                    file_name TEXT NOT NULL,
                    relative_path TEXT NOT NULL DEFAULT '',
                    page_no INTEGER,
                    heading_path TEXT NOT NULL DEFAULT '',
                    content TEXT NOT NULL,
                    parser_version TEXT NOT NULL DEFAULT '',
                    vector BLOB NOT NULL,
                    PRIMARY KEY (kb_id, file_id, chunk_index, embedding_model)
                );
                CREATE INDEX IF NOT EXISTS idx_lv_kb_model ON local_vectors (embedding_model, kb_id);
                """
            )
            with self._tx() as conn:
                cols = {
                    row["name"]
                    for row in conn.execute("PRAGMA table_info(binding_meta)").fetchall()
                }
                if "event_version" not in cols:
                    conn.execute(
                        "ALTER TABLE binding_meta ADD COLUMN event_version INTEGER NOT NULL DEFAULT 0"
                    )
                if "parser_version" not in cols:
                    conn.execute(
                        "ALTER TABLE binding_meta ADD COLUMN parser_version TEXT NOT NULL DEFAULT 'v1'"
                    )
                if "binding_audit_version" not in cols:
                    conn.execute(
                        "ALTER TABLE binding_meta ADD COLUMN binding_audit_version INTEGER NOT NULL DEFAULT 0"
                    )
                if "rebuild_attempts" not in cols:
                    conn.execute(
                        "ALTER TABLE binding_meta ADD COLUMN rebuild_attempts INTEGER NOT NULL DEFAULT 0"
                    )
                if "rebuild_next_retry_at" not in cols:
                    conn.execute(
                        "ALTER TABLE binding_meta ADD COLUMN rebuild_next_retry_at TEXT NOT NULL DEFAULT ''"
                    )
                if "backfill_attempts" not in cols:
                    conn.execute(
                        "ALTER TABLE binding_meta ADD COLUMN backfill_attempts INTEGER NOT NULL DEFAULT 0"
                    )
                if "backfill_next_retry_at" not in cols:
                    conn.execute(
                        "ALTER TABLE binding_meta ADD COLUMN backfill_next_retry_at TEXT NOT NULL DEFAULT ''"
                    )
                if "backfill_last_error" not in cols:
                    conn.execute(
                        "ALTER TABLE binding_meta ADD COLUMN backfill_last_error TEXT NOT NULL DEFAULT ''"
                    )
                vec_cols = {
                    row["name"]
                    for row in conn.execute("PRAGMA table_info(local_vectors)").fetchall()
                }
                if "parser_version" not in vec_cols:
                    conn.execute(
                        "ALTER TABLE local_vectors ADD COLUMN parser_version TEXT NOT NULL DEFAULT ''"
                    )

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    def get_chat_config(self) -> str | None:
        with self._lock:
            row = self._conn.execute("SELECT v FROM sync_state WHERE k = 'chat_config'").fetchone()
            return row["v"] if row else None

    def set_chat_config(self, encrypted: str | None) -> None:
        with self._tx() as conn:
            if encrypted is None:
                conn.execute("DELETE FROM sync_state WHERE k = 'chat_config'")
            else:
                conn.execute("INSERT OR REPLACE INTO sync_state (k, v) VALUES ('chat_config', ?)", (encrypted,))

    def get_last_event_id(self) -> int:
        with self._lock:
            row = self._conn.execute("SELECT v FROM sync_state WHERE k = 'last_event_id'").fetchone()
            return int(row["v"]) if row else 0

    def use_embedding_model(self, model: str) -> None:
        with self._tx() as conn:
            previous = conn.execute("SELECT v FROM sync_state WHERE k = 'embedding_model'").fetchone()
            if previous is not None and previous["v"] == model:
                return
            # 老数据库没有模型标记。保留全文索引与按模型区分的缓存，重新核实向量。
            conn.execute(
                "INSERT OR REPLACE INTO pending_index_status "
                "(kb_id, file_id, file_hash, index_status, chunk_count, error_message) "
                "SELECT bm.kb_id, bm.file_id, bm.file_hash, 'FTS_ONLY', "
                "(SELECT COUNT(*) FROM binding_chunks bc WHERE bc.kb_id = bm.kb_id AND bc.file_id = bm.file_id), "
                "'向量模型已变更或尚未核实，等待补建' FROM binding_meta bm WHERE bm.vector_ready = 1"
            )
            conn.execute(
                "UPDATE binding_meta SET vector_ready = 0, backfill_attempts = 0, "
                "backfill_next_retry_at = '', backfill_last_error = ''"
            )
            conn.execute("INSERT OR REPLACE INTO sync_state (k, v) VALUES ('embedding_model', ?)", (model,))

    def queue_index_status(
        self, kb_id: str, file_id: str, file_hash: str, status: str, chunk_count: int, error: str | None
    ) -> int:
        with self._tx() as conn:
            cur = conn.execute(
                "INSERT OR REPLACE INTO pending_index_status "
                "(kb_id, file_id, file_hash, index_status, chunk_count, error_message) VALUES (?, ?, ?, ?, ?, ?)",
                (kb_id, file_id, file_hash, status, chunk_count, error),
            )
            return cur.lastrowid

    def pending_status_ids(self, limit: int) -> list[int]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT id FROM pending_index_status ORDER BY last_attempt_at, id LIMIT ?", (limit,)
            )
            return [row["id"] for row in rows]

    def get_pending_status(self, report_id: int) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT kb_id, file_id, file_hash, index_status, chunk_count, error_message "
                "FROM pending_index_status WHERE id = ?", (report_id,)
            ).fetchone()
            return dict(row) if row else None

    def finish_status_attempt(self, report_id: int, delivered: bool) -> None:
        with self._tx() as conn:
            if delivered:
                conn.execute("DELETE FROM pending_index_status WHERE id = ?", (report_id,))
            else:
                conn.execute("UPDATE pending_index_status SET last_attempt_at = ? WHERE id = ?",
                             (datetime.now(timezone.utc).isoformat(), report_id))

    def set_last_event_id(self, event_id: int) -> None:
        with self._tx() as conn:
            current = self.get_last_event_id()
            if event_id <= current:
                return
            conn.execute(
                "INSERT INTO sync_state (k, v) VALUES ('last_event_id', ?) "
                "ON CONFLICT(k) DO UPDATE SET v = excluded.v",
                (str(event_id),),
            )

    def get_kb_deleted_version(self, kb_id: str) -> int:
        with self._lock:
            row = self._conn.execute(
                "SELECT deleted_event_id FROM kb_event_version WHERE kb_id = ?",
                (kb_id,),
            ).fetchone()
            return int(row["deleted_event_id"]) if row else 0

    def get_binding_effective_version(self, kb_id: str, file_id: str) -> tuple[int, bool]:
        with self._lock:
            b_row = self._conn.execute(
                "SELECT last_event_id, is_deleted FROM binding_event_version WHERE kb_id = ? AND file_id = ?",
                (kb_id, file_id),
            ).fetchone()
            b_ver = int(b_row["last_event_id"]) if b_row else 0
            b_del = bool(b_row["is_deleted"]) if b_row else False
            kb_ver = self.get_kb_deleted_version(kb_id)
            if kb_ver > 0 and kb_ver >= b_ver:
                return kb_ver, True
            return b_ver, b_del

    def record_binding_version(
        self, kb_id: str, file_id: str, event_id: int, *, is_deleted: bool
    ) -> None:
        if event_id <= 0:
            return
        now = datetime.now(timezone.utc).isoformat()
        with self._tx() as conn:
            conn.execute(
                "INSERT INTO binding_event_version (kb_id, file_id, last_event_id, is_deleted, updated_at) "
                "VALUES (?, ?, ?, ?, ?) "
                "ON CONFLICT(kb_id, file_id) DO UPDATE SET "
                "last_event_id = excluded.last_event_id, "
                "is_deleted = excluded.is_deleted, "
                "updated_at = excluded.updated_at "
                "WHERE excluded.last_event_id >= binding_event_version.last_event_id",
                (kb_id, file_id, event_id, 1 if is_deleted else 0, now),
            )

    def record_kb_deleted_version(self, kb_id: str, event_id: int) -> None:
        if event_id <= 0:
            return
        now = datetime.now(timezone.utc).isoformat()
        with self._tx() as conn:
            conn.execute(
                "INSERT INTO kb_event_version (kb_id, deleted_event_id, updated_at) VALUES (?, ?, ?) "
                "ON CONFLICT(kb_id) DO UPDATE SET "
                "deleted_event_id = excluded.deleted_event_id, "
                "updated_at = excluded.updated_at "
                "WHERE excluded.deleted_event_id >= kb_event_version.deleted_event_id",
                (kb_id, event_id, now),
            )
            conn.execute(
                "UPDATE binding_event_version SET last_event_id = ?, is_deleted = 1, updated_at = ? "
                "WHERE kb_id = ? AND last_event_id <= ?",
                (event_id, now, kb_id, event_id),
            )

    def is_binding_current(
        self,
        kb_id: str,
        file_id: str,
        file_hash: str,
        expected_event_version: int,
        *,
        require_pending_vector: bool = True,
    ) -> bool:
        with self._lock:
            row = self._conn.execute(
                "SELECT file_hash, vector_ready, event_version FROM binding_meta WHERE kb_id = ? AND file_id = ?",
                (kb_id, file_id),
            ).fetchone()
            if not row:
                return False
            if row["file_hash"] != file_hash:
                return False
            if int(row["event_version"]) != int(expected_event_version):
                return False
            if require_pending_vector and int(row["vector_ready"]) != 0:
                return False
            eff_ver, eff_del = self.get_binding_effective_version(kb_id, file_id)
            if eff_del or eff_ver > expected_event_version:
                return False
            return True

    def purge_obsolete_caches(self, current_parser_version: str) -> int:
        prefix = f"{current_parser_version}:%"
        with self._tx() as conn:
            c1 = conn.execute(
                "DELETE FROM content_chunks_cache WHERE parser_version <> ? AND parser_version NOT LIKE ?",
                (current_parser_version, prefix),
            ).rowcount
            c2 = conn.execute(
                "DELETE FROM content_vectors_cache WHERE parser_version <> ? AND parser_version NOT LIKE ?",
                (current_parser_version, prefix),
            ).rowcount
            return int(c1 or 0) + int(c2 or 0)

    def list_outdated_parser_bindings(
        self,
        current_parser_version: str,
        limit: int = 10,
        now_iso: str | None = None,
        required_audit_version: int = CURRENT_BINDING_AUDIT_VERSION,
    ) -> list[dict[str, Any]]:
        now = now_iso or datetime.now(timezone.utc).isoformat()
        with self._lock:
            rows = self._conn.execute(
                "SELECT kb_id, file_id, file_hash, file_name, relative_path, event_version, "
                "parser_version, binding_audit_version, rebuild_attempts "
                "FROM binding_meta "
                "WHERE (parser_version <> ? OR binding_audit_version < ?) "
                "AND (rebuild_next_retry_at = '' OR rebuild_next_retry_at <= ?) "
                "ORDER BY rebuild_attempts ASC, updated_at ASC LIMIT ?",
                (current_parser_version, required_audit_version, now, limit),
            ).fetchall()
            return [dict(r) for r in rows]

    def record_rebuild_failure(
        self, kb_id: str, file_id: str, backoff_seconds: float | None = None
    ) -> int:
        now = datetime.now(timezone.utc)
        with self._tx() as conn:
            row = conn.execute(
                "SELECT rebuild_attempts FROM binding_meta WHERE kb_id = ? AND file_id = ?",
                (kb_id, file_id),
            ).fetchone()
            if not row:
                return 0
            attempts = int(row["rebuild_attempts"] or 0) + 1
            delay = (
                float(backoff_seconds)
                if backoff_seconds is not None
                else float(min(3600, 30 * (2 ** min(attempts - 1, 7))))
            )
            next_retry = (now + timedelta(seconds=delay)).isoformat()
            conn.execute(
                "UPDATE binding_meta SET rebuild_attempts = ?, rebuild_next_retry_at = ?, updated_at = ? "
                "WHERE kb_id = ? AND file_id = ?",
                (attempts, next_retry, now.isoformat(), kb_id, file_id),
            )
            return attempts

    def record_backfill_failure(
        self,
        kb_id: str,
        file_id: str,
        error_msg: str = "",
        backoff_seconds: float | None = None,
    ) -> int:
        now = datetime.now(timezone.utc)
        with self._tx() as conn:
            row = conn.execute(
                "SELECT backfill_attempts FROM binding_meta WHERE kb_id = ? AND file_id = ?",
                (kb_id, file_id),
            ).fetchone()
            if not row:
                return 0
            attempts = int(row["backfill_attempts"] or 0) + 1
            delay = (
                float(backoff_seconds)
                if backoff_seconds is not None
                else float(min(3600, 30 * (2 ** min(attempts - 1, 7))))
            )
            next_retry = (now + timedelta(seconds=delay)).isoformat()
            conn.execute(
                "UPDATE binding_meta SET backfill_attempts = ?, backfill_next_retry_at = ?, "
                "backfill_last_error = ?, updated_at = ? "
                "WHERE kb_id = ? AND file_id = ?",
                (attempts, next_retry, (error_msg or "")[:300], now.isoformat(), kb_id, file_id),
            )
            return attempts

    def get_searchable_vector_bindings(
        self,
        pairs: list[tuple[str, str]],
        parser_version: str,
        min_binding_audit_version: int = CURRENT_BINDING_AUDIT_VERSION,
    ) -> dict[tuple[str, str], str]:
        if not pairs:
            return {}
        unique_pairs = list(dict.fromkeys(pairs))
        valid: dict[tuple[str, str], str] = {}
        with self._lock:
            for kb_id, file_id in unique_pairs:
                row = self._conn.execute(
                    "SELECT file_hash FROM binding_meta "
                    "WHERE kb_id = ? AND file_id = ? AND parser_version = ? "
                    "AND vector_ready = 1 AND binding_audit_version >= ?",
                    (kb_id, file_id, parser_version, min_binding_audit_version),
                ).fetchone()
                if row:
                    valid[(kb_id, file_id)] = row["file_hash"]
        return valid

    def get_cached_chunks(
        self,
        file_hash: str,
        parser_version: str,
        *,
        parser_type: str | None = None,
        chunk_size: int | None = None,
        chunk_overlap: int | None = None,
    ) -> list[ChunkItem] | None:
        cache_key = build_cache_parser_key(parser_version, parser_type, chunk_size, chunk_overlap)
        with self._lock:
            row = self._conn.execute(
                "SELECT chunks_json FROM content_chunks_cache WHERE file_hash = ? AND parser_version = ?",
                (file_hash, cache_key),
            ).fetchone()
            if not row:
                return None
            raw = json.loads(row["chunks_json"])
            if not raw:
                return None
            return [
                ChunkItem(
                    chunk_index=item["chunk_index"],
                    content=item["content"],
                    page_no=item.get("page_no"),
                    heading_path=item.get("heading_path", ""),
                )
                for item in raw
            ]

    def put_cached_chunks(
        self,
        file_hash: str,
        parser_version: str,
        chunks: list[ChunkItem],
        *,
        parser_type: str | None = None,
        chunk_size: int | None = None,
        chunk_overlap: int | None = None,
    ) -> None:
        if not chunks:
            return
        cache_key = build_cache_parser_key(parser_version, parser_type, chunk_size, chunk_overlap)
        payload = json.dumps(
            [
                {
                    "chunk_index": c.chunk_index,
                    "content": c.content,
                    "page_no": c.page_no,
                    "heading_path": c.heading_path,
                }
                for c in chunks
            ],
            ensure_ascii=False,
        )
        now = datetime.now(timezone.utc).isoformat()
        with self._tx() as conn:
            conn.execute(
                "INSERT INTO content_chunks_cache (file_hash, parser_version, chunks_json, updated_at) "
                "VALUES (?, ?, ?, ?) "
                "ON CONFLICT(file_hash, parser_version) DO UPDATE SET chunks_json = excluded.chunks_json, updated_at = excluded.updated_at",
                (file_hash, cache_key, payload, now),
            )

    def get_cached_vectors(
        self,
        file_hash: str,
        embedding_model: str,
        parser_version: str,
        *,
        parser_type: str | None = None,
        chunk_size: int | None = None,
        chunk_overlap: int | None = None,
    ) -> list[list[float]] | None:
        if not embedding_model:
            return None
        cache_key = build_cache_parser_key(parser_version, parser_type, chunk_size, chunk_overlap)
        with self._lock:
            row = self._conn.execute(
                "SELECT vectors_json FROM content_vectors_cache WHERE file_hash = ? AND embedding_model = ? AND parser_version = ?",
                (file_hash, embedding_model, cache_key),
            ).fetchone()
            if not row:
                return None
            return json.loads(row["vectors_json"])

    def put_cached_vectors(
        self,
        file_hash: str,
        embedding_model: str,
        parser_version: str,
        vectors: list[list[float]],
        *,
        parser_type: str | None = None,
        chunk_size: int | None = None,
        chunk_overlap: int | None = None,
    ) -> None:
        if not embedding_model or not vectors:
            return
        cache_key = build_cache_parser_key(parser_version, parser_type, chunk_size, chunk_overlap)
        now = datetime.now(timezone.utc).isoformat()
        payload = json.dumps(vectors)
        with self._tx() as conn:
            conn.execute(
                "INSERT INTO content_vectors_cache (file_hash, embedding_model, parser_version, vectors_json, updated_at) "
                "VALUES (?, ?, ?, ?, ?) "
                "ON CONFLICT(file_hash, embedding_model, parser_version) DO UPDATE SET vectors_json = excluded.vectors_json, updated_at = excluded.updated_at",
                (file_hash, embedding_model, cache_key, payload, now),
            )

    def replace_binding_fts(
        self,
        kb_id: str,
        file_id: str,
        file_hash: str,
        file_name: str,
        relative_path: str,
        chunks: list[ChunkItem],
        vector_ready: bool,
        event_version: int = 0,
        parser_version: str = "v2",
        binding_audit_version: int = CURRENT_BINDING_AUDIT_VERSION,
        status_message: str | None = None,
    ) -> int:
        now = datetime.now(timezone.utc).isoformat()
        with self._tx() as conn:
            conn.execute(
                "DELETE FROM binding_chunks WHERE kb_id = ? AND file_id = ?",
                (kb_id, file_id),
            )
            conn.execute(
                "DELETE FROM fts_chunks WHERE kb_id = ? AND file_id = ?",
                (kb_id, file_id),
            )
            for c in chunks:
                conn.execute(
                    "INSERT INTO binding_chunks (kb_id, file_id, file_hash, file_name, relative_path, chunk_index, page_no, heading_path, content) "
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    (kb_id, file_id, file_hash, file_name, relative_path, c.chunk_index, c.page_no, c.heading_path, c.content),
                )
                searchable = to_searchable_text(f"{file_name} {c.heading_path} {c.content}")
                conn.execute(
                    "INSERT INTO fts_chunks (kb_id, file_id, chunk_index, bigram_text) VALUES (?, ?, ?, ?)",
                    (kb_id, file_id, str(c.chunk_index), searchable),
                )
            conn.execute(
                "INSERT INTO binding_meta "
                "(kb_id, file_id, file_hash, file_name, relative_path, vector_ready, event_version, parser_version, binding_audit_version, rebuild_attempts, rebuild_next_retry_at, backfill_attempts, backfill_next_retry_at, backfill_last_error, updated_at) "
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, '', 0, '', '', ?) "
                "ON CONFLICT(kb_id, file_id) DO UPDATE SET file_hash = excluded.file_hash, file_name = excluded.file_name, "
                "relative_path = excluded.relative_path, vector_ready = excluded.vector_ready, "
                "event_version = excluded.event_version, parser_version = excluded.parser_version, "
                "binding_audit_version = excluded.binding_audit_version, "
                "rebuild_attempts = 0, rebuild_next_retry_at = '', "
                "backfill_attempts = 0, backfill_next_retry_at = '', backfill_last_error = '', "
                "updated_at = excluded.updated_at",
                (
                    kb_id,
                    file_id,
                    file_hash,
                    file_name,
                    relative_path,
                    1 if vector_ready else 0,
                    event_version,
                    parser_version,
                    binding_audit_version,
                    now,
                ),
            )
            if event_version > 0:
                conn.execute(
                    "INSERT INTO binding_event_version (kb_id, file_id, last_event_id, is_deleted, updated_at) "
                    "VALUES (?, ?, ?, 0, ?) "
                    "ON CONFLICT(kb_id, file_id) DO UPDATE SET "
                    "last_event_id = excluded.last_event_id, "
                    "is_deleted = 0, "
                    "updated_at = excluded.updated_at "
                    "WHERE excluded.last_event_id >= binding_event_version.last_event_id",
                    (kb_id, file_id, event_version, now),
                )
            return self.queue_index_status(
                kb_id, file_id, file_hash, "READY" if vector_ready else "FTS_ONLY", len(chunks), status_message
            )

    def mark_vector_ready(
        self,
        kb_id: str,
        file_id: str,
        file_hash: str,
        ready: bool,
        expected_event_version: int | None = None,
    ) -> bool:
        with self._tx() as conn:
            now = datetime.now(timezone.utc).isoformat()
            reset_clause = (
                ", backfill_attempts = 0, backfill_next_retry_at = '', backfill_last_error = ''"
                if ready
                else ""
            )
            if expected_event_version is not None:
                cur = conn.execute(
                    f"UPDATE binding_meta SET vector_ready = ?, updated_at = ?{reset_clause} "
                    "WHERE kb_id = ? AND file_id = ? AND file_hash = ? AND event_version = ?",
                    (1 if ready else 0, now, kb_id, file_id, file_hash, expected_event_version),
                )
            else:
                cur = conn.execute(
                    f"UPDATE binding_meta SET vector_ready = ?, updated_at = ?{reset_clause} "
                    "WHERE kb_id = ? AND file_id = ? AND file_hash = ?",
                    (1 if ready else 0, now, kb_id, file_id, file_hash),
                )
            return (cur.rowcount or 0) > 0

    def delete_binding(self, kb_id: str, file_id: str) -> None:
        with self._tx() as conn:
            conn.execute("DELETE FROM pending_index_status WHERE kb_id = ? AND file_id = ?", (kb_id, file_id))
            conn.execute("DELETE FROM binding_chunks WHERE kb_id = ? AND file_id = ?", (kb_id, file_id))
            conn.execute("DELETE FROM fts_chunks WHERE kb_id = ? AND file_id = ?", (kb_id, file_id))
            conn.execute("DELETE FROM binding_meta WHERE kb_id = ? AND file_id = ?", (kb_id, file_id))
            conn.execute("DELETE FROM local_vectors WHERE kb_id = ? AND file_id = ?", (kb_id, file_id))

    def delete_kb(self, kb_id: str) -> None:
        with self._tx() as conn:
            conn.execute("DELETE FROM pending_index_status WHERE kb_id = ?", (kb_id,))
            conn.execute("DELETE FROM binding_chunks WHERE kb_id = ?", (kb_id,))
            conn.execute("DELETE FROM fts_chunks WHERE kb_id = ?", (kb_id,))
            conn.execute("DELETE FROM binding_meta WHERE kb_id = ?", (kb_id,))
            conn.execute("DELETE FROM local_vectors WHERE kb_id = ?", (kb_id,))

    def list_pending_vector_bindings(
        self,
        limit: int = 20,
        parser_version: str | None = None,
        min_binding_audit_version: int = CURRENT_BINDING_AUDIT_VERSION,
        now_iso: str | None = None,
    ) -> list[dict[str, Any]]:
        now = now_iso or datetime.now(timezone.utc).isoformat()
        with self._lock:
            if parser_version is not None:
                rows = self._conn.execute(
                    "SELECT kb_id, file_id, file_hash, file_name, relative_path, event_version, parser_version "
                    "FROM binding_meta WHERE vector_ready = 0 AND parser_version = ? AND binding_audit_version >= ? "
                    "AND (backfill_next_retry_at = '' OR backfill_next_retry_at <= ?) "
                    "ORDER BY backfill_attempts ASC, updated_at ASC LIMIT ?",
                    (parser_version, min_binding_audit_version, now, limit),
                ).fetchall()
            else:
                rows = self._conn.execute(
                    "SELECT kb_id, file_id, file_hash, file_name, relative_path, event_version, parser_version "
                    "FROM binding_meta WHERE vector_ready = 0 "
                    "AND (backfill_next_retry_at = '' OR backfill_next_retry_at <= ?) "
                    "ORDER BY backfill_attempts ASC, updated_at ASC LIMIT ?",
                    (now, limit),
                ).fetchall()
            return [dict(r) for r in rows]

    def get_binding_chunks(self, kb_id: str, file_id: str) -> list[ChunkItem]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT chunk_index, page_no, heading_path, content FROM binding_chunks "
                "WHERE kb_id = ? AND file_id = ? ORDER BY chunk_index ASC",
                (kb_id, file_id),
            ).fetchall()
            return [
                ChunkItem(
                    chunk_index=r["chunk_index"],
                    page_no=r["page_no"],
                    heading_path=r["heading_path"],
                    content=r["content"],
                )
                for r in rows
            ]

    def search_fts(
        self,
        query: str,
        kb_ids: list[str],
        top_k: int = 12,
        parser_version: str | None = "v2",
        min_binding_audit_version: int = CURRENT_BINDING_AUDIT_VERSION,
    ) -> list[dict[str, Any]]:
        if not kb_ids:
            return []
        fts_expr = build_fts_query(query)
        if not fts_expr:
            return []
        placeholders = ",".join("?" for _ in kb_ids)
        version_clause = " AND bm.parser_version = ?" if parser_version is not None else ""
        sql = (
            "SELECT bc.kb_id, bc.file_id, bc.file_name, bc.relative_path, bc.chunk_index, "
            "bc.page_no, bc.heading_path, bc.content, (-bm25(fts_chunks)) AS score "
            "FROM fts_chunks "
            "JOIN binding_chunks bc ON fts_chunks.kb_id = bc.kb_id "
            "AND fts_chunks.file_id = bc.file_id "
            "AND CAST(fts_chunks.chunk_index AS INTEGER) = bc.chunk_index "
            "JOIN binding_meta bm ON bc.kb_id = bm.kb_id AND bc.file_id = bm.file_id "
            f"WHERE fts_chunks.bigram_text MATCH ? AND fts_chunks.kb_id IN ({placeholders}){version_clause} "
            "AND bm.binding_audit_version >= ? "
            "ORDER BY bm25(fts_chunks) ASC LIMIT ?"
        )
        params: list[Any] = [fts_expr, *kb_ids]
        if parser_version is not None:
            params.append(parser_version)
        params.append(min_binding_audit_version)
        params.append(top_k)
        with self._lock:
            rows = self._conn.execute(sql, params).fetchall()
            return [dict(r) for r in rows]
