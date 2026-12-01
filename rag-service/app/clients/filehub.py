from contextlib import asynccontextmanager
from collections.abc import AsyncIterator
from typing import Any
from urllib.parse import quote
import httpx

from ..config import Settings
from ..errors import PermanentIngestError


def _make_timeout(read_seconds: float) -> httpx.Timeout:
    return httpx.Timeout(connect=10.0, read=read_seconds, write=30.0, pool=10.0)


class FileHubClient:
    def __init__(
        self,
        settings: Settings,
        transport: httpx.AsyncBaseTransport | None = None,
        http_client: httpx.AsyncClient | None = None,
    ) -> None:
        self.base_url = settings.filehub_base_url.rstrip("/")
        self.secret = settings.rag_internal_secret.strip()
        self.max_file_bytes = max(1, int(getattr(settings, "max_index_file_bytes", 50 * 1024 * 1024)))
        self._transport = transport
        self._shared_client = http_client

    def _headers(self) -> dict[str, str]:
        return {"X-Rag-Internal-Secret": self.secret}

    def _url(self, path: str) -> str:
        return f"{self.base_url}{path}"

    @asynccontextmanager
    async def _client_ctx(self, read_timeout: float = 30.0) -> AsyncIterator[httpx.AsyncClient]:
        if self._shared_client is not None and self._transport is None:
            yield self._shared_client
            return
        async with httpx.AsyncClient(
            timeout=_make_timeout(read_timeout),
            transport=self._transport,
        ) as client:
            yield client

    async def download_file(self, file_id: str, max_bytes: int | None = None) -> bytes:
        limit = self.max_file_bytes if max_bytes is None else max(1, int(max_bytes))
        encoded_file_id = quote(str(file_id), safe="")
        url = self._url(f"/api/internal/rag/files/{encoded_file_id}/content")
        async with self._client_ctx(read_timeout=60.0) as client:
            async with client.stream(
                "GET",
                url,
                headers=self._headers(),
                timeout=_make_timeout(60.0),
            ) as resp:
                resp.raise_for_status()
                content_length = resp.headers.get("Content-Length")
                if content_length:
                    try:
                        if int(content_length) > limit:
                            raise PermanentIngestError(
                                f"文件体积 ({content_length} bytes) 超过索引上限 ({limit} bytes)"
                            )
                    except ValueError:
                        pass
                buf = bytearray()
                async for chunk in resp.aiter_bytes():
                    if not chunk:
                        continue
                    buf.extend(chunk)
                    if len(buf) > limit:
                        raise PermanentIngestError(
                            f"文件流式下载体积超过索引上限 ({limit} bytes)"
                        )
                return bytes(buf)

    async def pull_events(self, after_id: int = 0, limit: int = 100) -> list[dict[str, Any]]:
        url = self._url("/api/internal/rag/events")
        async with self._client_ctx(read_timeout=15.0) as client:
            resp = await client.get(
                url,
                headers=self._headers(),
                params={"afterId": after_id, "limit": limit},
                timeout=_make_timeout(15.0),
            )
            resp.raise_for_status()
            body = resp.json()
            return body.get("data") or []

    async def get_binding_state(self, kb_id: str, file_id: str) -> dict[str, Any]:
        encoded_kb_id = quote(str(kb_id), safe="")
        encoded_file_id = quote(str(file_id), safe="")
        url = self._url(f"/api/internal/rag/bindings/{encoded_kb_id}/{encoded_file_id}")
        async with self._client_ctx(read_timeout=10.0) as client:
            resp = await client.get(
                url,
                headers=self._headers(),
                timeout=_make_timeout(10.0),
            )
            resp.raise_for_status()
            body = resp.json()
            if body.get("code", 0) != 0:
                raise RuntimeError(body.get("msg") or f"查询绑定状态失败 code={body.get('code')}")
            data = body.get("data")
            if not isinstance(data, dict) or not isinstance(data.get("active"), bool):
                raise RuntimeError("绑定状态响应格式异常")
            if data["active"] and not (isinstance(data.get("fileHash"), str) and data["fileHash"].strip()):
                raise RuntimeError("有效绑定缺少文件哈希")
            return data

    async def report_index_status(
        self,
        kb_id: str,
        file_id: str,
        file_hash: str,
        index_status: str,
        chunk_count: int = 0,
        error_message: str | None = None,
    ) -> None:
        if not self.base_url or not self.secret:
            raise RuntimeError("索引状态回传缺少 file-hub 地址或内部密钥")
        url = self._url("/api/internal/rag/index-status")
        async with self._client_ctx(read_timeout=10.0) as client:
            resp = await client.post(
                url,
                headers=self._headers(),
                json={
                    "kbId": kb_id,
                    "fileId": file_id,
                    "fileHash": file_hash,
                    "indexStatus": index_status,
                    "chunkCount": chunk_count,
                    "errorMessage": error_message,
                },
                timeout=_make_timeout(10.0),
            )
            resp.raise_for_status()
            body = resp.json()
            if body.get("code") != 0:
                raise RuntimeError(body.get("msg") or "file-hub 未确认索引状态")
