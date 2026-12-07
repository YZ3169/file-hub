from contextlib import asynccontextmanager, contextmanager
from collections.abc import AsyncIterator
from functools import wraps
import hashlib
import ipaddress
import json
import socket
from typing import Any
from urllib.parse import urlparse
import httpx

from ..config import Settings


def _make_timeout(read_seconds: float) -> httpx.Timeout:
    return httpx.Timeout(connect=10.0, read=read_seconds, write=30.0, pool=10.0)


def private_model_url(base_url: str) -> str:
    """仅允许回环、RFC1918、IPv6 ULA 和 Docker 宿主机。连接使用已验证的数字地址。"""
    url = httpx.URL(base_url)
    host = url.host
    if host == "localhost":
        host = "127.0.0.1"
    elif host == "host.docker.internal":
        host = socket.gethostbyname(host)
    ip = ipaddress.ip_address(host)
    if not ip.is_loopback and not any(ip in ipaddress.ip_network(net) for net in (
        "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7"
    )):
        raise ValueError("非私有地址")
    return str(url.copy_with(host=str(ip)))


def uses_models(method):
    """保持同一入库或检索任务的模型与索引一致，任务之间仍可并行。"""
    @wraps(method)
    async def wrapped(self, *args, **kwargs):
        with self.llm.operation():
            return await method(self, *args, **kwargs)
    return wrapped


def _allows_empty_api_key(base_url: str) -> bool:
    """仅本机/内网/单标签容器服务地址允许省略 API Key，公网端点必须显式配置 Key。"""
    parsed = urlparse(base_url.strip())
    host = (parsed.hostname or "").lower()
    if not host:
        return False
    if (
        host in {"localhost", "host.docker.internal"}
        or host.endswith(".local")
        or host.endswith(".internal")
        or ("." not in host and ":" not in host and not host.isdigit())
    ):
        return True
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        return False
    return ip.is_loopback or ip.is_private or ip.is_link_local


def _endpoint_configured(base_url: str, model: str, api_key: str) -> bool:
    if not base_url.strip() or not model.strip():
        return False
    if api_key.strip():
        return True
    return _allows_empty_api_key(base_url)


class LlmClient:
    """统一 OpenAI 兼容协议客户端（支持 Embedding 与 Chat 分别配置厂商及可选 Rerank）。"""

    def __init__(
        self,
        settings: Settings,
        transport: httpx.AsyncBaseTransport | None = None,
        http_client: httpx.AsyncClient | None = None,
    ) -> None:
        self.settings = settings
        self._transport = transport
        self._shared_client = http_client
        self.private_mode = False
        self.active_operations = 0
        self.embedding_index = settings.embedding_model or "default"

    @contextmanager
    def operation(self):
        self.active_operations += 1
        try:
            yield
        finally:
            self.active_operations -= 1

    def configure(self, settings: Settings, private_mode: bool, managed_embedding: bool) -> None:
        self.settings = settings
        self.private_mode = private_mode
        self.embedding_index = settings.embedding_model or "default"
        if managed_embedding and settings.embedding_model:
            identity = settings.embedding_base_url.rstrip("/") + "\n" + settings.embedding_model
            self.embedding_index = "ui_" + hashlib.sha256(identity.encode()).hexdigest()

    def _base(self, url: str) -> str:
        return (private_model_url(url) if self.private_mode else url).rstrip("/")

    @asynccontextmanager
    async def _client_ctx(self, read_timeout: float) -> AsyncIterator[httpx.AsyncClient]:
        if not self.private_mode and self._shared_client is not None and self._transport is None:
            yield self._shared_client
            return
        async with httpx.AsyncClient(
            timeout=_make_timeout(read_timeout),
            transport=self._transport,
            trust_env=not self.private_mode,
            mounts=(
                {"all://127.0.0.1": None, "all://localhost": None, "all://[::1]": None}
                if self._transport is None and not self.private_mode
                else None
            ),
            follow_redirects=False,
        ) as client:
            yield client

    def embedding_configured(self) -> bool:
        return _endpoint_configured(
            self.settings.embedding_base_url,
            self.settings.embedding_model,
            self.settings.embedding_api_key,
        )

    def chat_configured(self) -> bool:
        return _endpoint_configured(
            self.settings.chat_base_url,
            self.settings.chat_model,
            self.settings.chat_api_key,
        )

    def rerank_configured(self) -> bool:
        return _endpoint_configured(
            self.settings.rerank_base_url,
            self.settings.rerank_model,
            self.settings.rerank_api_key,
        )

    async def embed_texts(self, texts: list[str]) -> list[list[float]]:
        if not texts:
            return []
        if not self.embedding_configured():
            raise RuntimeError("Embedding API 未配置")
        base = self._base(self.settings.embedding_base_url)
        headers = {"Content-Type": "application/json"}
        if self.settings.embedding_api_key:
            headers["Authorization"] = f"Bearer {self.settings.embedding_api_key}"

        vectors: list[list[float]] = []
        batch_size = 32
        async with self._client_ctx(read_timeout=60.0) as client:
            for i in range(0, len(texts), batch_size):
                batch = texts[i : i + batch_size]
                resp = await client.post(
                    f"{base}/embeddings",
                    headers=headers,
                    json={"model": self.settings.embedding_model, "input": batch},
                    timeout=_make_timeout(60.0),
                )
                resp.raise_for_status()
                data = resp.json().get("data")
                if not isinstance(data, list) or len(data) != len(batch):
                    actual = len(data) if isinstance(data, list) else -1
                    raise RuntimeError(
                        f"Embedding 响应条数不匹配: expected={len(batch)}, actual={actual}"
                    )
                data.sort(key=lambda item: item.get("index", 0))
                for item in data:
                    emb = item.get("embedding") if isinstance(item, dict) else None
                    if not isinstance(emb, list) or not emb:
                        raise RuntimeError("Embedding 响应缺少有效向量数据")
                    vectors.append([float(v) for v in emb])
        if len(vectors) != len(texts):
            raise RuntimeError(
                f"Embedding 返回向量总数不匹配: expected={len(texts)}, actual={len(vectors)}"
            )
        return vectors

    async def rerank(self, query: str, documents: list[str]) -> list[tuple[int, float]]:
        if not self.rerank_configured() or not documents:
            return []
        base = self._base(self.settings.rerank_base_url)
        headers = {"Content-Type": "application/json"}
        if self.settings.rerank_api_key:
            headers["Authorization"] = f"Bearer {self.settings.rerank_api_key}"
        async with self._client_ctx(read_timeout=20.0) as client:
            resp = await client.post(
                f"{base}/rerank",
                headers=headers,
                json={
                    "model": self.settings.rerank_model,
                    "query": query,
                    "documents": documents,
                    "top_n": len(documents),
                },
                timeout=_make_timeout(20.0),
            )
            resp.raise_for_status()
            results = resp.json().get("results", [])
        return [(int(r["index"]), float(r["relevance_score"])) for r in results]

    async def stream_chat(self, messages: list[dict[str, Any]]) -> AsyncIterator[str]:
        settings = self.settings
        if not self.chat_configured():
            raise RuntimeError("请联系系统管理员在知识库页面配置对话模型")
        base = self._base(settings.chat_base_url)
        headers = {"Content-Type": "application/json"}
        if settings.chat_api_key:
            headers["Authorization"] = f"Bearer {settings.chat_api_key}"

        async with self._client_ctx(read_timeout=180.0) as client:
            async with client.stream(
                "POST",
                f"{base}/chat/completions",
                headers=headers,
                json={
                    "model": settings.chat_model,
                    "messages": messages,
                    "stream": True,
                    "temperature": settings.chat_temperature,
                },
                timeout=_make_timeout(180.0),
            ) as resp:
                if not resp.is_success:
                    raise RuntimeError(f"LLM 请求失败 ({resp.status_code})")
                async for line in resp.aiter_lines():
                    if not line or not line.startswith("data:"):
                        continue
                    data = line[len("data:") :].strip()
                    if data == "[DONE]":
                        break
                    try:
                        chunk = json.loads(data)
                    except json.JSONDecodeError:
                        continue
                    choices = chunk.get("choices") or []
                    if not choices:
                        continue
                    delta = choices[0].get("delta") or {}
                    content = delta.get("content")
                    if content:
                        yield content
