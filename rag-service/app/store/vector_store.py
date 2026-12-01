from abc import ABC, abstractmethod
from array import array
import asyncio
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
import math
import re
from typing import Any
import uuid
import httpx

from ..chunker import ChunkItem
from .sqlite_store import CURRENT_BINDING_AUDIT_VERSION, SqliteStore

QDRANT_UPSERT_BATCH_SIZE = 64


def _make_timeout(read_seconds: float = 30.0) -> httpx.Timeout:
    return httpx.Timeout(connect=10.0, read=read_seconds, write=30.0, pool=10.0)


def _model_slug(model: str) -> str:
    cleaned = re.sub(r"[^a-zA-Z0-9]+", "_", (model or "default").strip().lower()).strip("_")
    return cleaned or "default"


def _cosine_similarity(a: list[float], b: array) -> float:
    if len(a) != len(b) or not a:
        return 0.0
    dot = 0.0
    norm_a = 0.0
    norm_b = 0.0
    for x, y in zip(a, b):
        dot += x * y
        norm_a += x * x
        norm_b += y * y
    denom = math.sqrt(norm_a) * math.sqrt(norm_b)
    return dot / denom if denom > 0 else 0.0


class VectorStore(ABC):
    @abstractmethod
    async def upsert_binding(
        self,
        kb_id: str,
        file_id: str,
        file_hash: str,
        file_name: str,
        relative_path: str,
        chunks: list[ChunkItem],
        vectors: list[list[float]],
        embedding_model: str,
        parser_version: str = "v2",
    ) -> None:
        raise NotImplementedError

    @abstractmethod
    async def delete_binding(self, kb_id: str, file_id: str) -> None:
        raise NotImplementedError

    @abstractmethod
    async def delete_kb(self, kb_id: str) -> None:
        raise NotImplementedError

    @abstractmethod
    async def search(
        self,
        query_vector: list[float],
        kb_ids: list[str],
        top_k: int,
        embedding_model: str,
    ) -> list[dict[str, Any]]:
        raise NotImplementedError


class LocalSqliteVectorStore(VectorStore):
    """桌面离线向量存储：将 float32 向量存于 SQLite，检索前按 kb_id 严格 SQL 预过滤。"""

    def __init__(self, sqlite_store: SqliteStore, parser_version: str = "v2") -> None:
        self.sqlite = sqlite_store
        self.parser_version = parser_version

    async def upsert_binding(
        self,
        kb_id: str,
        file_id: str,
        file_hash: str,
        file_name: str,
        relative_path: str,
        chunks: list[ChunkItem],
        vectors: list[list[float]],
        embedding_model: str,
        parser_version: str = "v2",
    ) -> None:
        model = embedding_model or "default"
        with self.sqlite.transaction() as conn:
            conn.execute(
                "DELETE FROM local_vectors WHERE kb_id = ? AND file_id = ?",
                (kb_id, file_id),
            )
            for chunk, vec in zip(chunks, vectors):
                blob = array("f", vec).tobytes()
                conn.execute(
                    "INSERT INTO local_vectors "
                    "(kb_id, file_id, chunk_index, embedding_model, file_hash, file_name, relative_path, page_no, heading_path, content, parser_version, vector) "
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    (
                        kb_id,
                        file_id,
                        chunk.chunk_index,
                        model,
                        file_hash,
                        file_name,
                        relative_path,
                        chunk.page_no,
                        chunk.heading_path,
                        chunk.content,
                        parser_version,
                        blob,
                    ),
                )

    async def delete_binding(self, kb_id: str, file_id: str) -> None:
        with self.sqlite.transaction() as conn:
            conn.execute(
                "DELETE FROM local_vectors WHERE kb_id = ? AND file_id = ?",
                (kb_id, file_id),
            )

    async def delete_kb(self, kb_id: str) -> None:
        with self.sqlite.transaction() as conn:
            conn.execute("DELETE FROM local_vectors WHERE kb_id = ?", (kb_id,))

    def _search_sync(
        self,
        query_vector: list[float],
        kb_ids: list[str],
        top_k: int,
        embedding_model: str,
    ) -> list[dict[str, Any]]:
        model = embedding_model or "default"
        placeholders = ",".join("?" for _ in kb_ids)
        if self.parser_version:
            sql = (
                "SELECT lv.kb_id, lv.file_id, lv.file_hash, lv.file_name, lv.relative_path, lv.chunk_index, "
                "lv.page_no, lv.heading_path, lv.content, lv.parser_version, lv.vector "
                "FROM local_vectors lv "
                "JOIN binding_meta bm ON lv.kb_id = bm.kb_id AND lv.file_id = bm.file_id "
                f"WHERE lv.embedding_model = ? AND lv.kb_id IN ({placeholders}) "
                "AND lv.parser_version = ? AND bm.parser_version = ? "
                "AND bm.vector_ready = 1 AND bm.binding_audit_version >= ? "
                "AND bm.file_hash = lv.file_hash"
            )
            params: list[Any] = [
                model,
                *kb_ids,
                self.parser_version,
                self.parser_version,
                CURRENT_BINDING_AUDIT_VERSION,
            ]
        else:
            sql = (
                "SELECT kb_id, file_id, file_hash, file_name, relative_path, chunk_index, page_no, heading_path, content, parser_version, vector "
                f"FROM local_vectors WHERE embedding_model = ? AND kb_id IN ({placeholders})"
            )
            params = [model, *kb_ids]
        with self.sqlite._lock:
            rows = self.sqlite._conn.execute(sql, params).fetchall()

        scored: list[dict[str, Any]] = []
        for r in rows:
            vec = array("f")
            vec.frombytes(r["vector"])
            score = _cosine_similarity(query_vector, vec)
            scored.append(
                {
                    "kb_id": r["kb_id"],
                    "file_id": r["file_id"],
                    "file_hash": r["file_hash"],
                    "parser_version": r["parser_version"],
                    "file_name": r["file_name"],
                    "relative_path": r["relative_path"],
                    "chunk_index": r["chunk_index"],
                    "page_no": r["page_no"],
                    "heading_path": r["heading_path"],
                    "content": r["content"],
                    "score": score,
                }
            )
        scored.sort(key=lambda item: item["score"], reverse=True)
        return scored[:top_k]

    async def search(
        self,
        query_vector: list[float],
        kb_ids: list[str],
        top_k: int,
        embedding_model: str,
    ) -> list[dict[str, Any]]:
        if not kb_ids or not query_vector:
            return []
        return await asyncio.to_thread(
            self._search_sync, query_vector, kb_ids, top_k, embedding_model
        )


class QdrantHttpVectorStore(VectorStore):
    """团队模式 Qdrant HTTP REST 客户端：Collection 按模型与维度命名，强制带 kb_id Pre-filter。"""

    def __init__(
        self,
        qdrant_url: str,
        api_key: str = "",
        transport: httpx.AsyncBaseTransport | None = None,
        parser_version: str = "v2",
        http_client: httpx.AsyncClient | None = None,
    ) -> None:
        self.base_url = qdrant_url.rstrip("/")
        self.api_key = api_key
        self._transport = transport
        self._shared_client = http_client
        self.parser_version = parser_version
        self._known_collections: dict[str, str] = {}

    def _headers(self) -> dict[str, str]:
        headers = {"Content-Type": "application/json"}
        if self.api_key:
            headers["api-key"] = self.api_key
        return headers

    def _url(self, path: str) -> str:
        return f"{self.base_url}{path}"

    @asynccontextmanager
    async def _client_ctx(self) -> AsyncIterator[httpx.AsyncClient]:
        if self._shared_client is not None and self._transport is None:
            yield self._shared_client
            return
        async with httpx.AsyncClient(
            timeout=_make_timeout(30.0),
            transport=self._transport,
        ) as client:
            yield client

    def collection_name(self, embedding_model: str, dim: int) -> str:
        return f"filehub_{_model_slug(embedding_model)}_{dim}"

    async def _ensure_collection(self, client: httpx.AsyncClient, col: str, dim: int) -> None:
        if col in self._known_collections:
            return
        resp = await client.get(
            self._url(f"/collections/{col}"),
            headers=self._headers(),
            timeout=_make_timeout(15.0),
        )
        if resp.status_code == 404:
            create_resp = await client.put(
                self._url(f"/collections/{col}"),
                headers=self._headers(),
                json={"vectors": {"size": dim, "distance": "Cosine"}},
                timeout=_make_timeout(30.0),
            )
            create_resp.raise_for_status()
        else:
            resp.raise_for_status()
        self._known_collections[col] = col

    async def upsert_binding(
        self,
        kb_id: str,
        file_id: str,
        file_hash: str,
        file_name: str,
        relative_path: str,
        chunks: list[ChunkItem],
        vectors: list[list[float]],
        embedding_model: str,
        parser_version: str = "v2",
    ) -> None:
        if not chunks or not vectors:
            return
        dim = len(vectors[0])
        col = self.collection_name(embedding_model, dim)
        points = []
        for chunk, vec in zip(chunks, vectors):
            pid = str(uuid.uuid5(uuid.NAMESPACE_URL, f"{kb_id}:{file_id}:{chunk.chunk_index}"))
            points.append(
                {
                    "id": pid,
                    "vector": vec,
                    "payload": {
                        "kb_id": kb_id,
                        "file_id": file_id,
                        "file_hash": file_hash,
                        "file_name": file_name,
                        "relative_path": relative_path,
                        "chunk_index": chunk.chunk_index,
                        "page_no": chunk.page_no,
                        "heading_path": chunk.heading_path,
                        "content": chunk.content,
                        "parser_version": parser_version,
                    },
                }
            )
        async with self._client_ctx() as client:
            await self._ensure_collection(client, col, dim)
            await self._delete_points(
                client,
                col,
                {
                    "must": [
                        {"key": "kb_id", "match": {"value": kb_id}},
                        {"key": "file_id", "match": {"value": file_id}},
                    ]
                },
            )
            for i in range(0, len(points), QDRANT_UPSERT_BATCH_SIZE):
                batch = points[i : i + QDRANT_UPSERT_BATCH_SIZE]
                resp = await client.put(
                    self._url(f"/collections/{col}/points?wait=true"),
                    headers=self._headers(),
                    json={"points": batch},
                    timeout=_make_timeout(30.0),
                )
                if resp.status_code == 404:
                    self._known_collections.pop(col, None)
                    await self._ensure_collection(client, col, dim)
                    resp = await client.put(
                        self._url(f"/collections/{col}/points?wait=true"),
                        headers=self._headers(),
                        json={"points": batch},
                        timeout=_make_timeout(30.0),
                    )
                resp.raise_for_status()

    async def delete_binding(self, kb_id: str, file_id: str) -> None:
        async with self._client_ctx() as client:
            cols = await self._list_collections(client)
            flt = {
                "must": [
                    {"key": "kb_id", "match": {"value": kb_id}},
                    {"key": "file_id", "match": {"value": file_id}},
                ]
            }
            for col in cols:
                await self._delete_points(client, col, flt)

    async def delete_kb(self, kb_id: str) -> None:
        async with self._client_ctx() as client:
            cols = await self._list_collections(client)
            flt = {"must": [{"key": "kb_id", "match": {"value": kb_id}}]}
            for col in cols:
                await self._delete_points(client, col, flt)

    async def search(
        self,
        query_vector: list[float],
        kb_ids: list[str],
        top_k: int,
        embedding_model: str,
    ) -> list[dict[str, Any]]:
        if not kb_ids or not query_vector:
            return []
        col = self.collection_name(embedding_model, len(query_vector))
        must_filters: list[dict[str, Any]] = [
            {"key": "kb_id", "match": {"any": kb_ids}},
        ]
        if self.parser_version:
            must_filters.append({"key": "parser_version", "match": {"value": self.parser_version}})
        async with self._client_ctx() as client:
            resp = await client.post(
                self._url(f"/collections/{col}/points/search"),
                headers=self._headers(),
                json={
                    "vector": query_vector,
                    "limit": top_k,
                    "with_payload": True,
                    "filter": {"must": must_filters},
                },
                timeout=_make_timeout(30.0),
            )
            if resp.status_code == 404:
                self._known_collections.pop(col, None)
                return []
            resp.raise_for_status()
            data = resp.json()
        results: list[dict[str, Any]] = []
        for item in data.get("result", []):
            p = item.get("payload") or {}
            point_version = p.get("parser_version") or ""
            if self.parser_version and point_version != self.parser_version:
                continue
            results.append(
                {
                    "kb_id": p.get("kb_id", ""),
                    "file_id": p.get("file_id", ""),
                    "file_hash": p.get("file_hash", ""),
                    "parser_version": point_version,
                    "file_name": p.get("file_name", ""),
                    "relative_path": p.get("relative_path", ""),
                    "chunk_index": p.get("chunk_index", 0),
                    "page_no": p.get("page_no"),
                    "heading_path": p.get("heading_path", ""),
                    "content": p.get("content", ""),
                    "score": float(item.get("score", 0.0)),
                }
            )
        return results

    async def _list_collections(self, client: httpx.AsyncClient) -> list[str]:
        resp = await client.get(
            self._url("/collections"),
            headers=self._headers(),
            timeout=_make_timeout(15.0),
        )
        if resp.status_code == 404:
            return []
        resp.raise_for_status()
        cols = resp.json().get("result", {}).get("collections", [])
        return [c["name"] for c in cols if c.get("name", "").startswith("filehub_")]

    async def _delete_points(self, client: httpx.AsyncClient, col: str, flt: dict[str, Any]) -> None:
        resp = await client.post(
            self._url(f"/collections/{col}/points/delete?wait=true"),
            headers=self._headers(),
            json={"filter": flt},
            timeout=_make_timeout(30.0),
        )
        if resp.status_code == 404:
            self._known_collections.pop(col, None)
        else:
            resp.raise_for_status()
