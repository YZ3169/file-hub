import asyncio
import base64
from contextlib import aclosing
import hmac
import json
import logging
from pathlib import Path
from typing import Literal

from cryptography.fernet import Fernet, InvalidToken
from fastapi import APIRouter, Depends, HTTPException
import httpx
from pydantic import BaseModel, Field, SecretStr

from .auth import verify_internal_secret
from .clients.llm import LlmClient, _allows_empty_api_key, private_model_url
from .config import Settings
from .store.sqlite_store import SqliteStore


Kind = Literal["chat", "embedding", "rerank"]
SUFFIX = {"chat": "/chat/completions", "embedding": "/embeddings", "rerank": "/rerank"}


class Endpoint(BaseModel):
    baseUrl: str = Field(max_length=2048)
    model: str = Field(max_length=256)
    apiKey: SecretStr | None = None
    enabled: bool | None = True


class ChatConfigUpdate(Endpoint):
    # 保留原对话配置字段，旧版客户端未提交的其余设置保持不变。
    embedding: Endpoint | None = None
    rerank: Endpoint | None = None
    privateMode: bool | None = None


class ConnectionTest(Endpoint):
    kind: Kind
    privateMode: bool = False


def _base_url(value: str, kind: str) -> str:
    base = value.strip().rstrip("/").removesuffix(SUFFIX[kind]).rstrip("/")
    try:
        url = httpx.URL(base)
    except httpx.InvalidURL:
        return ""
    if (
        url.scheme not in ("http", "https")
        or not url.host
        or url.userinfo
        or (url.port is not None and not 1 <= url.port <= 65535)
        or any(c in base for c in "?#\\")
        or any(c.isspace() for c in base)
    ):
        return ""
    return base


def _check_private(base: str) -> None:
    try:
        private_model_url(base)
    except (ValueError, OSError, httpx.InvalidURL):
        raise HTTPException(403, "Private endpoint required") from None


def _endpoint_values(req: Endpoint, kind: str, current: Settings, private: bool) -> dict:
    base = model = api_key = ""
    if req.enabled is not False:
        base = _base_url(req.baseUrl, kind)
        model = req.model.strip()
        if not base or not model or not model.isprintable():
            raise HTTPException(400, "Invalid model or base URL")
        if private:
            _check_private(base)
        local = _allows_empty_api_key(base)
        if not local and httpx.URL(base).scheme != "https":
            raise HTTPException(400, "HTTPS required")
        # 只在服务类型与地址均未更改时保留凭据。
        if req.apiKey is not None:
            api_key = req.apiKey.get_secret_value().strip()
        elif base == _base_url(getattr(current, f"{kind}_base_url"), kind):
            api_key = getattr(current, f"{kind}_api_key")
        if not api_key and not local:
            raise HTTPException(409, "API key required")
        if len(api_key) > 4096 or any(not "!" <= c <= "~" for c in api_key):
            raise HTTPException(422, "Invalid API key")
    return {f"{kind}_base_url": base, f"{kind}_model": model, f"{kind}_api_key": api_key}


async def _probe(client: LlmClient, kind: Kind) -> None:
    if kind == "embedding":
        await client.embed_texts(["connection test"])
    elif kind == "rerank":
        results = await client.rerank("test", ["connection test"])
        if not results or results[0][0] != 0:
            raise ValueError("Invalid rerank response")
    else:
        async with aclosing(client.stream_chat([{"role": "user", "content": "Reply OK."}])) as stream:
            if not await anext(stream, None):
                raise ValueError("Empty chat response")


def chat_config_router(store: SqliteStore, llm: LlmClient) -> APIRouter:
    router = APIRouter(prefix="/internal/chat/config", dependencies=[Depends(verify_internal_secret)])
    defaults = llm.settings
    key = hmac.digest(defaults.rag_internal_secret.strip().encode(), b"filehub/chat-config/v1", "sha256")
    cipher = Fernet(base64.urlsafe_b64encode(key))
    saved = store.get_chat_config()
    overrides = {}
    if saved:
        try:
            overrides = json.loads(cipher.decrypt(saved))
        except InvalidToken:
            logging.warning("无法解密模型配置，请重新配置或恢复默认设置")
            overrides = {f"{kind}_{field}": "" for kind in SUFFIX for field in ("base_url", "model", "api_key")}
            overrides["private_mode"] = True

    def apply(values: dict, *, persist: bool):
        nonlocal overrides
        private = values.get("private_mode", False)
        settings = defaults.model_copy(update={k: v for k, v in values.items() if k != "private_mode"})
        default_embed = (_base_url(defaults.embedding_base_url, "embedding"), defaults.embedding_model.strip())
        current_embed = (_base_url(settings.embedding_base_url, "embedding"), settings.embedding_model.strip())
        managed_embedding = current_embed != default_embed
        if persist:
            if llm.active_operations:
                raise HTTPException(423, "Models busy")
            if private:
                for kind in SUFFIX:
                    base = getattr(settings, f"{kind}_base_url")
                    if base:
                        _check_private(base)
            # 配置与向量就绪标记同一事务提交。写入失败时保留原运行配置。
            candidate = LlmClient(settings)
            candidate.configure(settings, private, managed_embedding)
            with store.transaction():
                store.set_chat_config(cipher.encrypt(json.dumps(values).encode()).decode() if values else None)
                store.use_embedding_model(candidate.embedding_index)
        overrides = values
        llm.configure(settings, private, managed_embedding)

    apply(overrides, persist=False)

    def summary(kind: str):
        return {
            "baseUrl": _base_url(getattr(llm.settings, f"{kind}_base_url"), kind),
            "model": getattr(llm.settings, f"{kind}_model"),
            "hasApiKey": bool(getattr(llm.settings, f"{kind}_api_key").strip()),
        }

    @router.get("")
    async def read():
        return {
            **summary("chat"), "embedding": summary("embedding"), "rerank": summary("rerank"),
            "privateMode": llm.private_mode, "overridden": bool(overrides),
            "ollamaBaseUrl": "http://host.docker.internal:11434/v1" if Path("/.dockerenv").exists()
            else "http://127.0.0.1:11434/v1",
        }

    @router.put("")
    async def save(req: ChatConfigUpdate):
        private = llm.private_mode if req.privateMode is None else req.privateMode
        values = {**overrides, "private_mode": private}
        for kind, endpoint in (("chat", req), ("embedding", req.embedding), ("rerank", req.rerank)):
            if endpoint is not None:
                values.update(_endpoint_values(endpoint, kind, llm.settings, private))
        apply(values, persist=True)
        return await read()

    @router.post("/test")
    async def test(req: ConnectionTest):
        if req.enabled is False:
            raise HTTPException(400, "Endpoint disabled")
        private = llm.private_mode or req.privateMode
        values = _endpoint_values(req, req.kind, llm.settings, private)
        probe = LlmClient(
            defaults.model_copy(update=values),
            transport=llm._transport,
            http_client=llm._shared_client,
        )
        probe.private_mode = private
        try:
            with llm.operation():
                await asyncio.wait_for(_probe(probe, req.kind), timeout=20)
        except (TimeoutError, httpx.TimeoutException):
            raise HTTPException(504, "Probe timed out") from None
        except Exception:
            raise HTTPException(502, "Probe failed") from None
        return await read()

    @router.delete("")
    async def reset():
        apply({}, persist=True)
        return await read()

    return router
