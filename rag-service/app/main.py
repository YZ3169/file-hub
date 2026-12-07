import asyncio
from contextlib import asynccontextmanager
from fastapi import Depends, FastAPI, HTTPException, status
from fastapi.responses import StreamingResponse
import httpx

from .auth import is_valid_internal_secret, verify_internal_secret
from .chat_config import chat_config_router
from .clients.filehub import FileHubClient
from .clients.llm import LlmClient
from .config import Settings, get_settings
from .errors import IngestQueueFullError
from .ingest import IngestService
from .models import ChatStreamRequest, RagEventsBatchRequest, SearchRequest, SearchResponse
from .qa import QaService
from .store.sqlite_store import SqliteStore
from .store.vector_store import LocalSqliteVectorStore, QdrantHttpVectorStore, VectorStore


def create_app(custom_settings: Settings | None = None) -> FastAPI:
    settings = custom_settings or get_settings()

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        if not settings.disable_background_tasks and not is_valid_internal_secret(
            settings.rag_internal_secret
        ):
            await app.state.http_client.aclose()
            app.state.sqlite.close()
            raise RuntimeError(
                "RAG_INTERNAL_SECRET 未配置或仍为公开占位口令，请设置强随机 FILE_HUB_RAG_INTERNAL_SECRET（或 RAG_INTERNAL_SECRET）后再启动 rag-service"
            )
        stop_event = asyncio.Event()
        tasks: list[asyncio.Task] = []
        if not settings.disable_background_tasks:
            tasks.append(asyncio.create_task(app.state.ingest.run_queue_worker(stop_event)))
            tasks.append(asyncio.create_task(app.state.ingest.run_sync_loop(stop_event)))
        try:
            yield
        finally:
            stop_event.set()
            for t in tasks:
                t.cancel()
            if tasks:
                await asyncio.gather(*tasks, return_exceptions=True)
            await app.state.http_client.aclose()
            app.state.sqlite.close()

    app = FastAPI(title="file-hub RAG Service", version="0.1.0", lifespan=lifespan)
    http_client = httpx.AsyncClient(
        timeout=httpx.Timeout(connect=10.0, read=60.0, write=30.0, pool=10.0),
        # 桌面伴生服务必须直接访问本机，外部模型仍可沿用系统代理。
        mounts={"all://127.0.0.1": None, "all://localhost": None, "all://[::1]": None},
    )
    sqlite_store = SqliteStore(settings.sqlite_path)
    vector_store: VectorStore = (
        QdrantHttpVectorStore(
            settings.qdrant_url,
            settings.qdrant_api_key,
            parser_version=settings.parser_version,
            http_client=http_client,
        )
        if settings.qdrant_mode.lower() == "server"
        else LocalSqliteVectorStore(sqlite_store, parser_version=settings.parser_version)
    )
    filehub_client = FileHubClient(settings, http_client=http_client)
    llm_client = LlmClient(settings, http_client=http_client)
    app.include_router(chat_config_router(sqlite_store, llm_client))
    ingest_service = IngestService(
        settings,
        sqlite_store,
        vector_store,
        filehub_client,
        llm_client,
        http_client=http_client,
    )
    qa_service = QaService(settings, sqlite_store, vector_store, llm_client)

    app.state.settings = settings
    app.state.http_client = http_client
    app.state.sqlite = sqlite_store
    app.state.vectors = vector_store
    app.state.filehub = filehub_client
    app.state.llm = llm_client
    app.state.ingest = ingest_service
    app.state.qa = qa_service

    @app.get("/health")
    async def health():
        return {
            "status": "ok",
            "qdrantMode": settings.qdrant_mode.lower(),
            "embeddingModel": llm_client.settings.embedding_model,
            "rerankModel": llm_client.settings.rerank_model if llm_client.rerank_configured() else "",
            "privateMode": llm_client.private_mode,
            "chatModel": llm_client.settings.chat_model,
            "embeddingConfigured": llm_client.embedding_configured(),
            "chatConfigured": llm_client.chat_configured(),
            "message": "RAG 服务运行正常",
        }

    @app.post("/internal/events", dependencies=[Depends(verify_internal_secret)])
    async def receive_events(req: RagEventsBatchRequest, sync: bool = False):
        if settings.disable_background_tasks or sync:
            failed = 0
            for ev in req.events:
                result = await ingest_service.process_event(ev)
                if result == "FAILED" or (
                    ev.eventType in ("BINDING_REMOVE", "KB_DELETED") and result == "FAILED_PERMANENT"
                ):
                    failed += 1
            if sync and failed > 0:
                raise HTTPException(
                    status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                    detail=f"同步处理 RAG 事件存在 {failed} 条临时失败，请稍后重试",
                )
            return {"accepted": len(req.events)}
        try:
            accepted = await ingest_service.enqueue_events(req.events)
        except IngestQueueFullError as exc:
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=str(exc),
            ) from exc
        return {"accepted": accepted}

    @app.post("/internal/search", response_model=SearchResponse, dependencies=[Depends(verify_internal_secret)])
    async def search(req: SearchRequest):
        hits, mode = await qa_service.hybrid_search(req.query, req.kb_ids, top_k=req.top_k)
        return SearchResponse(hits=hits, retrievalMode=mode)

    @app.post("/internal/chat/stream", dependencies=[Depends(verify_internal_secret)])
    async def chat_stream(req: ChatStreamRequest):
        return StreamingResponse(
            qa_service.stream_chat(
                query=req.query,
                kb_ids=req.kb_ids,
                strict_mode=req.strict_mode,
                top_k=req.top_k,
                history=req.history,
            ),
            media_type="text/event-stream",
        )

    return app
