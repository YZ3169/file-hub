import asyncio
import hashlib
import sqlite3
import pytest

from app.chunker import ChunkItem
from app.clients.llm import LlmClient
from app.config import Settings
from app.ingest import IngestService
from app.models import RagEventItem
from app.qa import QaService
from app.store.sqlite_store import SqliteStore
from app.store.vector_store import LocalSqliteVectorStore


class StubFileHubClient:
    def __init__(
        self,
        content_map: dict[str, bytes],
        events: list[dict] | None = None,
        binding_states: dict[tuple[str, str], dict | Exception] | None = None,
    ) -> None:
        self.content_map = content_map
        self.events = events or []
        self.binding_states = binding_states or {}
        self.download_calls = 0
        self.reports: list[dict] = []

    async def download_file(self, file_id: str) -> bytes:
        self.download_calls += 1
        val = self.content_map[file_id]
        if isinstance(val, Exception):
            raise val
        return val

    async def pull_events(self, after_id: int = 0, limit: int = 100):
        return [ev for ev in self.events if ev["id"] > after_id][:limit]

    async def get_binding_state(self, kb_id: str, file_id: str) -> dict:
        state = self.binding_states.get((kb_id, file_id))
        if isinstance(state, Exception):
            raise state
        if state is not None:
            return state
        return {"active": True, "fileHash": hashlib.sha256(self.content_map[file_id]).hexdigest()}

    async def report_index_status(self, **kwargs):
        self.reports.append(kwargs)


class FlakyLlmClient(LlmClient):
    def __init__(self, settings: Settings, fail_embed: bool = False) -> None:
        super().__init__(settings)
        self.fail_embed = fail_embed
        self.embed_calls = 0

    async def embed_texts(self, texts: list[str]) -> list[list[float]]:
        self.embed_calls += 1
        if self.fail_embed:
            raise RuntimeError("Embedding API 暂时不可达")
        return [[1.0, 0.0, float(i + 1)] for i, _ in enumerate(texts)]


@pytest.mark.asyncio
async def test_final_status_retried_after_restart_without_reindexing(tmp_path, monkeypatch):
    settings = Settings(sqlite_path=str(tmp_path / "rag.db"),
                        embedding_base_url="http://mock/v1", embedding_model="test")
    content = b"meeting notes"
    filehub = StubFileHubClient({"f1": content})
    llm = FlakyLlmClient(settings)
    event = RagEventItem(id=1, eventType="BINDING_UPSERT", kbId="team", fileId="f1",
                         fileHash=hashlib.sha256(content).hexdigest(), payload={"fileName": "notes.txt"})
    sqlite = SqliteStore(settings.sqlite_path)
    ingest = IngestService(settings, sqlite, LocalSqliteVectorStore(sqlite), filehub, llm)

    async def fail_callback(**kwargs):
        raise ConnectionError("上游暂不可达")

    with monkeypatch.context() as patch:
        patch.setattr(filehub, "report_index_status", fail_callback)
        assert await ingest.process_event(event) == "READY"
        assert sqlite.get_last_event_id() == 1
        assert len(sqlite.pending_status_ids(10)) == 1
    sqlite.close()

    sqlite = SqliteStore(settings.sqlite_path)
    resumed = IngestService(settings, sqlite, LocalSqliteVectorStore(sqlite), filehub, llm)
    assert await resumed.process_event(event) == "STALE"
    await resumed.retry_pending_statuses()
    await resumed.retry_pending_statuses()
    assert [r["index_status"] for r in filehub.reports] == ["READY"]
    assert sqlite.pending_status_ids(10) == []
    assert filehub.download_calls == llm.embed_calls == 1
    sqlite.close()


@pytest.mark.asyncio
@pytest.mark.parametrize("legacy_db", [False, True])
async def test_changed_or_unknown_embedding_model_backfills_existing_bindings(tmp_path, legacy_db):
    settings = Settings(sqlite_path=str(tmp_path / "rag.db"),
                        embedding_base_url="http://mock/v1", embedding_model="model-a")
    content = b"meeting notes"
    filehub = StubFileHubClient({"f1": content})
    sqlite = SqliteStore(settings.sqlite_path)
    ingest = IngestService(settings, sqlite, LocalSqliteVectorStore(sqlite), filehub, FlakyLlmClient(settings))
    event = RagEventItem(id=1, eventType="BINDING_UPSERT", kbId="team", fileId="f1",
                         fileHash=hashlib.sha256(content).hexdigest(), payload={"fileName": "notes.txt"})
    assert await ingest.process_event(event) == "READY"
    if legacy_db:
        with sqlite.transaction() as conn:
            conn.execute("DELETE FROM sync_state WHERE k = 'embedding_model'")
    sqlite.close()

    settings = settings.model_copy(update={"embedding_model": "model-b"})
    sqlite = SqliteStore(settings.sqlite_path)
    vectors = LocalSqliteVectorStore(sqlite)
    llm = FlakyLlmClient(settings)
    resumed = IngestService(settings, sqlite, vectors, filehub, llm)
    assert sqlite.search_fts("meeting", ["team"])
    assert not await vectors.search([1.0, 0.0, 1.0], ["team"], 1, "model-b")
    await resumed.retry_pending_statuses()
    assert filehub.reports[-1]["index_status"] == "FTS_ONLY"
    assert await resumed.backfill_pending_vectors() == 1
    assert (await vectors.search([1.0, 0.0, 1.0], ["team"], 1, "model-b"))[0]["file_id"] == "f1"
    assert filehub.reports[-1]["index_status"] == "READY"
    assert filehub.download_calls == llm.embed_calls == 1
    sqlite.close()

    sqlite = SqliteStore(settings.sqlite_path)
    restarted = IngestService(settings, sqlite, LocalSqliteVectorStore(sqlite), filehub, llm)
    assert await restarted.backfill_pending_vectors() == 0
    sqlite.close()


@pytest.mark.asyncio
async def test_ingest_deduplicates_by_file_hash():
    settings = Settings(
        sqlite_path=":memory:",
        embedding_base_url="http://mock/v1",
        embedding_model="text-embed-test",
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite)
    policy_bytes = "# 制度\n报销需要发票和审批单。".encode("utf-8")
    filehub = StubFileHubClient({"f1": policy_bytes, "f2": policy_bytes})
    llm = FlakyLlmClient(settings, fail_embed=False)
    ingest = IngestService(settings, sqlite, vec, filehub, llm)  # type: ignore[arg-type]

    same_hash = hashlib.sha256(policy_bytes).hexdigest()
    s1 = await ingest.process_event(
        RagEventItem(
            id=1,
            eventType="BINDING_UPSERT",
            kbId="kb-1",
            fileId="f1",
            fileHash=same_hash,
            payload={"fileId": "f1", "fileHash": same_hash, "fileName": "policy.md", "relativePath": "policy.md"},
        )
    )
    s2 = await ingest.process_event(
        RagEventItem(
            id=2,
            eventType="BINDING_UPSERT",
            kbId="kb-2",
            fileId="f2",
            fileHash=same_hash,
            payload={"fileId": "f2", "fileHash": same_hash, "fileName": "policy.md", "relativePath": "policy.md"},
        )
    )
    assert s1 == "READY"
    assert s2 == "READY"
    assert filehub.download_calls == 1
    assert llm.embed_calls == 1
    assert sqlite.get_last_event_id() == 2


@pytest.mark.asyncio
async def test_ingest_falls_back_to_fts_only_and_backfills_vectors():
    settings = Settings(
        sqlite_path=":memory:",
        embedding_base_url="http://mock/v1",
        embedding_model="text-embed-test",
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite)
    flow_bytes = "团队报销流程需要主管审批。".encode("utf-8")
    filehub = StubFileHubClient({"f1": flow_bytes})
    llm = FlakyLlmClient(settings, fail_embed=True)
    ingest = IngestService(settings, sqlite, vec, filehub, llm)  # type: ignore[arg-type]

    h = hashlib.sha256(flow_bytes).hexdigest()
    status = await ingest.process_event(
        RagEventItem(
            id=10,
            eventType="BINDING_UPSERT",
            kbId="kb-1",
            fileId="f1",
            fileHash=h,
            payload={"fileId": "f1", "fileHash": h, "fileName": "flow.txt", "relativePath": "flow.txt"},
        )
    )
    assert status == "FTS_ONLY"
    fts_hits = sqlite.search_fts("报销流程", ["kb-1"], top_k=5)
    assert len(fts_hits) == 1

    # 恢复 Embedding 后自动补建向量
    llm.fail_embed = False
    upgraded = await ingest.backfill_pending_vectors()
    assert upgraded == 1
    assert filehub.reports[-1]["index_status"] == "READY"


@pytest.mark.asyncio
async def test_ingest_discards_stale_event_when_downloaded_hash_mismatches():
    settings = Settings(
        sqlite_path=":memory:",
        embedding_base_url="http://mock/v1",
        embedding_model="text-embed-test",
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite)

    old_bytes = "旧版机密内容：Alpha".encode("utf-8")
    new_bytes = "新版公开内容：Beta".encode("utf-8")
    old_hash = hashlib.sha256(old_bytes).hexdigest()
    new_hash = hashlib.sha256(new_bytes).hexdigest()

    # 下载 f1 时文件已被覆盖为新版内容，但队列中仍留存 old_hash 的旧事件
    filehub = StubFileHubClient(
        {"f1": new_bytes, "f2": old_bytes},
        binding_states={("kb-1", "f1"): {"active": True, "fileHash": old_hash}},
    )
    llm = FlakyLlmClient(settings, fail_embed=False)
    ingest = IngestService(settings, sqlite, vec, filehub, llm)  # type: ignore[arg-type]

    stale_status = await ingest.process_event(
        RagEventItem(
            id=1,
            eventType="BINDING_UPSERT",
            kbId="kb-1",
            fileId="f1",
            fileHash=old_hash,
            payload={"fileId": "f1", "fileHash": old_hash, "fileName": "doc.txt", "relativePath": "doc.txt"},
        )
    )
    assert stale_status == "STALE"
    assert sqlite.get_cached_chunks(old_hash, settings.parser_version) is None
    assert sqlite.search_fts("Beta", ["kb-1"], top_k=5) == []
    assert filehub.reports == []

    # 另一知识库中仍保留旧版的文件命中真实旧内容，绝不能检索到新版 Beta
    ok_status = await ingest.process_event(
        RagEventItem(
            id=2,
            eventType="BINDING_UPSERT",
            kbId="kb-2",
            fileId="f2",
            fileHash=old_hash,
            payload={"fileId": "f2", "fileHash": old_hash, "fileName": "doc.txt", "relativePath": "doc.txt"},
        )
    )
    assert ok_status == "READY"
    assert sqlite.search_fts("Beta", ["kb-2"], top_k=5) == []
    assert len(sqlite.search_fts("Alpha", ["kb-2"], top_k=5)) == 1
    assert new_hash != old_hash


class FlakyVectorStore(LocalSqliteVectorStore):
    def __init__(self, sqlite_store: SqliteStore) -> None:
        super().__init__(sqlite_store)
        self.fail_delete = False

    async def delete_binding(self, kb_id: str, file_id: str) -> None:
        if self.fail_delete:
            raise RuntimeError("Qdrant 暂时不可达")
        await super().delete_binding(kb_id, file_id)


@pytest.mark.asyncio
async def test_push_failure_does_not_advance_cursor_past_failed_event():
    settings = Settings(sqlite_path=":memory:")
    sqlite = SqliteStore(":memory:")
    vec = FlakyVectorStore(sqlite)
    doc_bytes = "安全文档正文".encode("utf-8")
    doc_hash = hashlib.sha256(doc_bytes).hexdigest()
    filehub = StubFileHubClient({"f2": doc_bytes})
    llm = FlakyLlmClient(settings)
    ingest = IngestService(settings, sqlite, vec, filehub, llm)  # type: ignore[arg-type]

    vec.fail_delete = True
    s1 = await ingest.process_event(
        RagEventItem(id=1, eventType="BINDING_REMOVE", kbId="kb-1", fileId="f1", fileHash="c" * 64)
    )
    assert s1 == "FAILED"
    assert sqlite.get_last_event_id() == 0

    # 后续事件 2 成功时，因前置事件 1 未成功，游标不得跳过 1
    s2 = await ingest.process_event(
        RagEventItem(
            id=2,
            eventType="BINDING_UPSERT",
            kbId="kb-2",
            fileId="f2",
            fileHash=doc_hash,
            payload={"fileId": "f2", "fileHash": doc_hash, "fileName": "safe.txt", "relativePath": "safe.txt"},
        )
    )
    assert s2 == "FTS_ONLY"
    assert sqlite.get_last_event_id() == 0


@pytest.mark.asyncio
async def test_pull_missed_events_halts_on_failure_and_recovers_on_retry():
    settings = Settings(
        sqlite_path=":memory:",
        filehub_base_url="http://filehub:8081",
        rag_internal_secret="sec-123",
    )
    sqlite = SqliteStore(":memory:")
    vec = FlakyVectorStore(sqlite)
    doc1 = "甲骨文协议".encode("utf-8")
    doc2 = "量子加密指南".encode("utf-8")
    h1 = hashlib.sha256(doc1).hexdigest()
    h2 = hashlib.sha256(doc2).hexdigest()

    events = [
        {
            "id": 10,
            "eventType": "BINDING_UPSERT",
            "kbId": "kb-1",
            "fileId": "f10",
            "fileHash": h1,
            "payload": {"fileId": "f10", "fileHash": h1, "fileName": "a.txt", "relativePath": "a.txt"},
        },
        {
            "id": 12,
            "eventType": "BINDING_REMOVE",
            "kbId": "kb-1",
            "fileId": "f12",
            "fileHash": "d" * 64,
            "payload": {},
        },
        {
            "id": 15,
            "eventType": "BINDING_UPSERT",
            "kbId": "kb-1",
            "fileId": "f15",
            "fileHash": h2,
            "payload": {"fileId": "f15", "fileHash": h2, "fileName": "b.txt", "relativePath": "b.txt"},
        },
    ]
    filehub = StubFileHubClient({"f10": doc1, "f15": doc2}, events=events)
    llm = FlakyLlmClient(settings)
    ingest = IngestService(settings, sqlite, vec, filehub, llm)  # type: ignore[arg-type]

    vec.fail_delete = True
    processed_first = await ingest.pull_missed_events_once()
    assert processed_first == 1
    assert sqlite.get_last_event_id() == 10
    assert sqlite.search_fts("量子加密", ["kb-1"], top_k=5) == []

    # 恢复后再次补拉，应从 10 之后重放 12 和 15 并推进游标至 15
    vec.fail_delete = False
    processed_second = await ingest.pull_missed_events_once()
    assert processed_second == 2
    assert sqlite.get_last_event_id() == 15
    assert len(sqlite.search_fts("量子加密", ["kb-1"], top_k=5)) == 1


@pytest.mark.asyncio
async def test_stale_push_after_pull_remove_cannot_resurrect_binding():
    settings = Settings(
        sqlite_path=":memory:",
        filehub_base_url="http://filehub:8081",
        rag_internal_secret="sec-123",
        embedding_base_url="http://mock/v1",
        embedding_model="text-embed-test",
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite)
    doc_bytes = "机密合同正文：违约金条款".encode("utf-8")
    doc_hash = hashlib.sha256(doc_bytes).hexdigest()

    events = [
        {
            "id": 1,
            "eventType": "BINDING_UPSERT",
            "kbId": "kb-team",
            "fileId": "f1",
            "fileHash": doc_hash,
            "payload": {"fileId": "f1", "fileHash": doc_hash, "fileName": "contract.txt", "relativePath": "contract.txt"},
        },
        {
            "id": 2,
            "eventType": "BINDING_REMOVE",
            "kbId": "kb-team",
            "fileId": "f1",
            "fileHash": doc_hash,
            "payload": {},
        },
    ]
    filehub = StubFileHubClient({"f1": doc_bytes}, events=events)
    llm = FlakyLlmClient(settings)
    ingest = IngestService(settings, sqlite, vec, filehub, llm)  # type: ignore[arg-type]

    assert await ingest.pull_missed_events_once() == 2
    assert sqlite.get_last_event_id() == 2

    # 迟到的旧绑定推送（id=1）必须被持久化版本拦截，不得从缓存重建全文或向量索引
    late_status = await ingest.process_event(
        RagEventItem(
            id=1,
            eventType="BINDING_UPSERT",
            kbId="kb-team",
            fileId="f1",
            fileHash=doc_hash,
            payload={"fileId": "f1", "fileHash": doc_hash, "fileName": "contract.txt", "relativePath": "contract.txt"},
        )
    )
    assert late_status == "STALE"
    assert sqlite.search_fts("违约金条款", ["kb-team"], top_k=5) == []
    assert await vec.search([1.0, 0.0, 1.0], ["kb-team"], 5, "text-embed-test") == []

    # 删除整库事件（id=5）同样阻断迟到的更早绑定事件（id=3）
    assert await ingest.process_event(RagEventItem(id=5, eventType="KB_DELETED", kbId="kb-gone")) == "KB_DELETED"
    late_kb_status = await ingest.process_event(
        RagEventItem(
            id=3,
            eventType="BINDING_UPSERT",
            kbId="kb-gone",
            fileId="f2",
            fileHash=doc_hash,
            payload={"fileId": "f2", "fileHash": doc_hash, "fileName": "contract.txt", "relativePath": "contract.txt"},
        )
    )
    assert late_kb_status == "STALE"
    assert sqlite.search_fts("违约金条款", ["kb-gone"], top_k=5) == []


@pytest.mark.asyncio
async def test_backfill_does_not_write_vectors_after_concurrent_unbind():
    settings = Settings(
        sqlite_path=":memory:",
        embedding_base_url="http://mock/v1",
        embedding_model="text-embed-test",
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite)
    doc_bytes = "待解绑文档：内部审计方案".encode("utf-8")
    doc_hash = hashlib.sha256(doc_bytes).hexdigest()
    filehub = StubFileHubClient({"f1": doc_bytes})

    embed_started = asyncio.Event()
    allow_embed_finish = asyncio.Event()

    class BlockingLlmClient(LlmClient):
        def __init__(self, cfg: Settings) -> None:
            super().__init__(cfg)
            self.fail = True

        async def embed_texts(self, texts: list[str]) -> list[list[float]]:
            if self.fail:
                raise RuntimeError("Embedding 暂不可用")
            embed_started.set()
            await allow_embed_finish.wait()
            return [[1.0, 0.0, 1.0] for _ in texts]

    llm = BlockingLlmClient(settings)
    ingest = IngestService(settings, sqlite, vec, filehub, llm)  # type: ignore[arg-type]

    assert (
        await ingest.process_event(
            RagEventItem(
                id=1,
                eventType="BINDING_UPSERT",
                kbId="kb-1",
                fileId="f1",
                fileHash=doc_hash,
                payload={"fileId": "f1", "fileHash": doc_hash, "fileName": "audit.txt", "relativePath": "audit.txt"},
            )
        )
        == "FTS_ONLY"
    )

    llm.fail = False
    backfill_task = asyncio.create_task(ingest.backfill_pending_vectors())
    await embed_started.wait()

    # 在等待外部 Embedding 返回期间发生解绑
    assert (
        await ingest.process_event(
            RagEventItem(id=2, eventType="BINDING_REMOVE", kbId="kb-1", fileId="f1", fileHash=doc_hash)
        )
        == "REMOVED"
    )

    allow_embed_finish.set()
    upgraded = await backfill_task
    assert upgraded == 0
    assert await vec.search([1.0, 0.0, 1.0], ["kb-1"], 5, "text-embed-test") == []
    assert sqlite.search_fts("内部审计方案", ["kb-1"], top_k=5) == []
    assert all(r["index_status"] != "READY" for r in filehub.reports)


@pytest.mark.asyncio
async def test_parser_version_v2_ignores_polluted_v1_cache_and_rebuilds_indices():
    default_settings = Settings(sqlite_path=":memory:")
    assert default_settings.parser_version == "v2"

    settings = Settings(
        sqlite_path=":memory:",
        embedding_base_url="http://mock/v1",
        embedding_model="text-embed-test",
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite)

    authentic_bytes = "真实历史内容：原始版本规范".encode("utf-8")
    authentic_hash = hashlib.sha256(authentic_bytes).hexdigest()
    polluted_chunks = [ChunkItem(chunk_index=0, content="被旧版污染的新版正文：误入缓存", page_no=None, heading_path="")]

    # 模拟旧版 v1 写入的污染缓存与索引记录
    sqlite.put_cached_chunks(authentic_hash, "v1", polluted_chunks)
    sqlite.put_cached_vectors(authentic_hash, "text-embed-test", "v1", [[0.0, 1.0, 0.0]])
    sqlite.replace_binding_fts(
        "kb-legacy",
        "f-legacy",
        authentic_hash,
        "legacy.txt",
        "legacy.txt",
        polluted_chunks,
        vector_ready=True,
        event_version=1,
        parser_version="v1",
    )
    await vec.upsert_binding(
        "kb-legacy",
        "f-legacy",
        authentic_hash,
        "legacy.txt",
        "legacy.txt",
        polluted_chunks,
        [[0.0, 1.0, 0.0]],
        "text-embed-test",
        parser_version="v1",
    )

    filehub = StubFileHubClient({"f-legacy": authentic_bytes})
    llm = FlakyLlmClient(settings)
    ingest = IngestService(settings, sqlite, vec, filehub, llm)  # type: ignore[arg-type]

    removed_cache_rows = sqlite.purge_obsolete_caches(settings.parser_version)
    assert removed_cache_rows == 2
    assert sqlite.get_cached_chunks(authentic_hash, "v1") is None

    rebuilt = await ingest.rebuild_outdated_bindings()
    assert rebuilt == 1
    assert sqlite.list_outdated_parser_bindings(settings.parser_version) == []
    assert sqlite.search_fts("误入缓存", ["kb-legacy"], top_k=5) == []
    assert len(sqlite.search_fts("原始版本规范", ["kb-legacy"], top_k=5)) == 1
    vec_hits = await vec.search([1.0, 0.0, 1.0], ["kb-legacy"], 5, "text-embed-test")
    assert len(vec_hits) == 1
    assert "原始版本规范" in vec_hits[0]["content"]
    assert filehub.reports[-1]["index_status"] == "READY"

    # 若实例未配置 Embedding，重建也应清除旧版污染向量并降级为 FTS_ONLY
    sqlite_no_emb = SqliteStore(":memory:")
    vec_no_emb = LocalSqliteVectorStore(sqlite_no_emb)
    sqlite_no_emb.replace_binding_fts(
        "kb-legacy-2",
        "f-legacy-2",
        authentic_hash,
        "legacy.txt",
        "legacy.txt",
        polluted_chunks,
        vector_ready=True,
        event_version=1,
        parser_version="v1",
    )
    await vec_no_emb.upsert_binding(
        "kb-legacy-2",
        "f-legacy-2",
        authentic_hash,
        "legacy.txt",
        "legacy.txt",
        polluted_chunks,
        [[0.0, 1.0, 0.0]],
        "default",
        parser_version="v1",
    )
    no_emb_settings = Settings(sqlite_path=":memory:")
    ingest_no_emb = IngestService(
        no_emb_settings,
        sqlite_no_emb,
        vec_no_emb,
        StubFileHubClient({"f-legacy-2": authentic_bytes}),  # type: ignore[arg-type]
        FlakyLlmClient(no_emb_settings),
    )
    assert await ingest_no_emb.rebuild_outdated_bindings() == 1
    assert sqlite_no_emb.search_fts("误入缓存", ["kb-legacy-2"], top_k=5) == []
    assert len(sqlite_no_emb.search_fts("原始版本规范", ["kb-legacy-2"], top_k=5)) == 1
    assert await vec_no_emb.search([0.0, 1.0, 0.0], ["kb-legacy-2"], 5, "default") == []


@pytest.mark.asyncio
async def test_unrebuilt_and_download_failing_v1_indices_are_excluded_from_search_and_qa():
    settings = Settings(
        sqlite_path=":memory:",
        embedding_base_url="http://mock/v1",
        embedding_model="text-embed-test",
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite, parser_version=settings.parser_version)
    class TopicLlmClient(LlmClient):
        async def embed_texts(self, texts: list[str]) -> list[list[float]]:
            return [
                [0.0, 1.0, 0.0] if "高管" in t else [1.0, 0.0, 0.0]
                for t in texts
            ]

    topic_llm = TopicLlmClient(settings)
    qa = QaService(settings, sqlite, vec, topic_llm)

    authentic_bytes = "真实历史内容：差旅报销标准".encode("utf-8")
    authentic_hash = hashlib.sha256(authentic_bytes).hexdigest()
    polluted_chunks = [ChunkItem(chunk_index=0, content="被旧版误入的新版正文：高管秘密分红", page_no=None, heading_path="")]

    # 写入未升级的 v1 FTS 与向量索引
    sqlite.replace_binding_fts(
        "kb-upgrade",
        "f-upgrade",
        authentic_hash,
        "legacy.txt",
        "legacy.txt",
        polluted_chunks,
        vector_ready=True,
        event_version=1,
        parser_version="v1",
    )
    await vec.upsert_binding(
        "kb-upgrade",
        "f-upgrade",
        authentic_hash,
        "legacy.txt",
        "legacy.txt",
        polluted_chunks,
        [[0.0, 1.0, 0.0]],
        "text-embed-test",
        parser_version="v1",
    )

    # 1. 重建尚未执行前，检索与问答均不得命中旧版 v1 正文或向量
    hits_before, _ = await qa.hybrid_search("高管秘密分红", ["kb-upgrade"], top_k=5)
    assert hits_before == []
    chat_before = "".join([frame async for frame in qa.stream_chat("高管秘密分红", ["kb-upgrade"], strict_mode=True)])
    assert "未检索到" in chat_before
    assert "高管秘密分红" not in chat_before

    # 2. 原文下载持续失败时，索引保持 v1 且始终不可检索
    failing_client = StubFileHubClient(
        {"f-upgrade": RuntimeError("上游存储暂时不可达")},  # type: ignore[dict-item]
        binding_states={("kb-upgrade", "f-upgrade"): {"active": True, "fileHash": authentic_hash}},
    )
    ingest = IngestService(settings, sqlite, vec, failing_client, topic_llm)  # type: ignore[arg-type]
    assert await ingest.rebuild_outdated_bindings() == 0
    hits_during_fail, _ = await qa.hybrid_search("高管秘密分红", ["kb-upgrade"], top_k=5)
    assert hits_during_fail == []

    # 3. 存储恢复、重建完成后，真实内容进入 v2 索引并可正常检索
    failing_client.content_map["f-upgrade"] = authentic_bytes
    sqlite._conn.execute("UPDATE binding_meta SET rebuild_next_retry_at = ''")
    sqlite._conn.commit()
    assert await ingest.rebuild_outdated_bindings() == 1

    hits_after, _ = await qa.hybrid_search("差旅报销标准", ["kb-upgrade"], top_k=5)
    assert len(hits_after) == 1
    assert "差旅报销标准" in hits_after[0].snippet
    assert await qa.hybrid_search("高管秘密分红", ["kb-upgrade"], top_k=5) == ([], "HYBRID")


@pytest.mark.asyncio
async def test_rebuild_verifies_binding_state_and_cleans_residual_unbound_binding():
    settings = Settings(
        sqlite_path=":memory:",
        embedding_base_url="http://mock/v1",
        embedding_model="text-embed-test",
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite, parser_version=settings.parser_version)
    llm = FlakyLlmClient(settings)
    qa = QaService(settings, sqlite, vec, llm)

    doc_bytes = "已解绑但原文件仍存在：绝密预算".encode("utf-8")
    doc_hash = hashlib.sha256(doc_bytes).hexdigest()
    old_chunks = [ChunkItem(chunk_index=0, content="已解绑但原文件仍存在：绝密预算", page_no=None, heading_path="")]

    # 残留一条旧版 v1 绑定：原文件仍存在且哈希一致，但 Java 端已经解绑
    sqlite.replace_binding_fts(
        "kb-team",
        "f-unbound",
        doc_hash,
        "secret.txt",
        "secret.txt",
        old_chunks,
        vector_ready=True,
        event_version=1,
        parser_version="v1",
    )
    await vec.upsert_binding(
        "kb-team",
        "f-unbound",
        doc_hash,
        "secret.txt",
        "secret.txt",
        old_chunks,
        [[1.0, 0.0, 1.0]],
        "text-embed-test",
        parser_version="v1",
    )

    # 先模拟 Java 端暂时不可确认绑定状态：不得重建升级为 v2，且不可检索
    unconfirmed_client = StubFileHubClient(
        {"f-unbound": doc_bytes},
        binding_states={("kb-team", "f-unbound"): RuntimeError("Java 服务不可达")},
    )
    ingest_unconfirmed = IngestService(settings, sqlite, vec, unconfirmed_client, llm)  # type: ignore[arg-type]
    assert await ingest_unconfirmed.rebuild_outdated_bindings() == 0
    assert await qa.hybrid_search("绝密预算", ["kb-team"], top_k=5) == ([], "HYBRID")
    assert unconfirmed_client.download_calls == 0

    # Java 端确认已解绑（active=false）：即使原文仍在，也必须彻底清除索引而非重新建库
    unbound_client = StubFileHubClient(
        {"f-unbound": doc_bytes},
        binding_states={("kb-team", "f-unbound"): {"active": False}},
    )
    sqlite._conn.execute("UPDATE binding_meta SET rebuild_next_retry_at = ''")
    sqlite._conn.commit()
    ingest_unbound = IngestService(settings, sqlite, vec, unbound_client, llm)  # type: ignore[arg-type]
    assert await ingest_unbound.rebuild_outdated_bindings() == 1
    assert unbound_client.download_calls == 0
    assert sqlite.list_outdated_parser_bindings(settings.parser_version) == []
    assert sqlite.get_binding_chunks("kb-team", "f-unbound") == []
    assert await vec.search([1.0, 0.0, 1.0], ["kb-team"], 5, "text-embed-test") == []
    assert await qa.hybrid_search("绝密预算", ["kb-team"], top_k=5) == ([], "HYBRID")


@pytest.mark.asyncio
async def test_rebuild_isolates_per_binding_failure_with_backoff_and_sync_loop_recovers():
    settings = Settings(
        sqlite_path=":memory:",
        filehub_base_url="http://filehub:8081",
        rag_internal_secret="sec-123",
        embedding_base_url="http://mock/v1",
        embedding_model="text-embed-test",
        sync_poll_interval_seconds=0,
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite, parser_version=settings.parser_version)

    class BadTopicLlmClient(LlmClient):
        async def embed_texts(self, texts: list[str]) -> list[list[float]]:
            out = []
            for t in texts:
                if "旧坏" in t:
                    out.append([0.0, 1.0, 0.0])
                elif "安全" in t:
                    out.append([0.0, 0.0, 1.0])
                else:
                    out.append([1.0, 0.0, 0.0])
            return out

    llm = BadTopicLlmClient(settings)
    qa = QaService(settings, sqlite, vec, llm)

    # 坏文档（损坏的 .docx）+ 正常文档
    bad_bytes = b"not-a-valid-zip-docx"
    bad_hash = hashlib.sha256(bad_bytes).hexdigest()
    good_bytes = "正常待重建文档：研发规范".encode("utf-8")
    good_hash = hashlib.sha256(good_bytes).hexdigest()

    sqlite.replace_binding_fts(
        "kb-1",
        "f-bad",
        bad_hash,
        "broken.docx",
        "broken.docx",
        [ChunkItem(chunk_index=0, content="旧坏内容", page_no=None, heading_path="")],
        vector_ready=True,
        event_version=1,
        parser_version="v1",
    )
    sqlite.replace_binding_fts(
        "kb-1",
        "f-good",
        good_hash,
        "good.txt",
        "good.txt",
        [ChunkItem(chunk_index=0, content="旧好内容", page_no=None, heading_path="")],
        vector_ready=True,
        event_version=2,
        parser_version="v1",
    )

    # 再加一条增量事件 f-new，验证 run_sync_loop 异常后下一轮仍继续补拉
    new_bytes = "增量新文档：安全审计".encode("utf-8")
    new_hash = hashlib.sha256(new_bytes).hexdigest()
    events = [
        {
            "id": 10,
            "eventType": "BINDING_UPSERT",
            "kbId": "kb-1",
            "fileId": "f-new",
            "fileHash": new_hash,
            "payload": {"fileId": "f-new", "fileHash": new_hash, "fileName": "new.txt", "relativePath": "new.txt"},
        }
    ]
    filehub = StubFileHubClient({"f-bad": bad_bytes, "f-good": good_bytes, "f-new": new_bytes}, events=events)
    ingest = IngestService(settings, sqlite, vec, filehub, llm)  # type: ignore[arg-type]

    # 单条解析异常不应阻断同批正常绑定重建
    rebuilt = await ingest.rebuild_outdated_bindings(limit=10)
    assert rebuilt == 1
    bad_row = sqlite._conn.execute(
        "SELECT parser_version, rebuild_attempts, rebuild_next_retry_at FROM binding_meta WHERE kb_id = 'kb-1' AND file_id = 'f-bad'"
    ).fetchone()
    assert bad_row["parser_version"] == "v1"
    assert bad_row["rebuild_attempts"] == 1
    assert bad_row["rebuild_next_retry_at"] != ""

    # 紧接着再次调用时，已退避的坏绑定会被跳过
    assert sqlite.list_outdated_parser_bindings(settings.parser_version) == []
    good_hits, _ = await qa.hybrid_search("研发规范", ["kb-1"], top_k=5)
    assert len(good_hits) == 1
    assert await qa.hybrid_search("旧坏内容", ["kb-1"], top_k=5) == ([], "HYBRID")

    # 验证 run_sync_loop 遇到单轮未预期异常不会退出，下一周期仍可正常补拉事件
    stop_event = asyncio.Event()
    pull_calls = 0
    orig_pull = ingest.pull_missed_events_once

    async def flaky_pull_once() -> int:
        nonlocal pull_calls
        pull_calls += 1
        if pull_calls == 1:
            raise RuntimeError("第一轮模拟未预期异常")
        res = await orig_pull()
        stop_event.set()
        return res

    ingest.pull_missed_events_once = flaky_pull_once  # type: ignore[method-assign]
    await asyncio.wait_for(ingest.run_sync_loop(stop_event), timeout=5.0)
    assert pull_calls >= 2
    assert sqlite.get_last_event_id() == 10
    new_hits, _ = await qa.hybrid_search("安全审计", ["kb-1"], top_k=5)
    assert len(new_hits) == 1


@pytest.mark.asyncio
async def test_legacy_v2_binding_requires_audit_before_search_and_cleans_unbound(tmp_path):
    db_path = tmp_path / "legacy_v2.db"
    unbound_bytes = "旧版v2错误重建的已解绑文档：绝密裁员名单".encode("utf-8")
    active_bytes = "旧版v2正常保留文档：季度财务汇总".encode("utf-8")
    unbound_hash = hashlib.sha256(unbound_bytes).hexdigest()
    active_hash = hashlib.sha256(active_bytes).hexdigest()

    # 构造上一版升级后（无 binding_audit_version、无 local_vectors.parser_version）的存量库
    conn = sqlite3.connect(str(db_path))
    conn.executescript(
        """
        CREATE TABLE binding_meta (
            kb_id TEXT NOT NULL,
            file_id TEXT NOT NULL,
            file_hash TEXT NOT NULL,
            file_name TEXT NOT NULL,
            relative_path TEXT NOT NULL DEFAULT '',
            vector_ready INTEGER NOT NULL DEFAULT 0,
            event_version INTEGER NOT NULL DEFAULT 0,
            parser_version TEXT NOT NULL DEFAULT 'v1',
            updated_at TEXT NOT NULL,
            PRIMARY KEY (kb_id, file_id)
        );
        CREATE TABLE binding_chunks (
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
        CREATE VIRTUAL TABLE fts_chunks USING fts5(
            kb_id UNINDEXED,
            file_id UNINDEXED,
            chunk_index UNINDEXED,
            bigram_text
        );
        CREATE TABLE local_vectors (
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
            vector BLOB NOT NULL,
            PRIMARY KEY (kb_id, file_id, chunk_index, embedding_model)
        );
        """
    )
    conn.close()

    sqlite = SqliteStore(str(db_path))
    vec = LocalSqliteVectorStore(sqlite, parser_version="v2")
    settings = Settings(
        sqlite_path=str(db_path),
        embedding_base_url="http://mock/v1",
        embedding_model="text-embed-test",
    )

    class AuditTopicLlm(LlmClient):
        async def embed_texts(self, texts: list[str]) -> list[list[float]]:
            return [
                [0.0, 1.0, 0.0] if "绝密裁员" in t else [1.0, 0.0, 0.0]
                for t in texts
            ]

    llm = AuditTopicLlm(settings)
    qa = QaService(settings, sqlite, vec, llm)

    # 模拟上一版直接写入了 parser_version='v2' 且尚未做过权限复核（binding_audit_version=0）
    sqlite.replace_binding_fts(
        "kb-1",
        "f-unbound-v2",
        unbound_hash,
        "layoff.txt",
        "layoff.txt",
        [ChunkItem(chunk_index=0, content="旧版v2错误重建的已解绑文档：绝密裁员名单", page_no=None, heading_path="")],
        vector_ready=True,
        event_version=1,
        parser_version="v2",
        binding_audit_version=0,
    )
    await vec.upsert_binding(
        "kb-1",
        "f-unbound-v2",
        unbound_hash,
        "layoff.txt",
        "layoff.txt",
        [ChunkItem(chunk_index=0, content="旧版v2错误重建的已解绑文档：绝密裁员名单", page_no=None, heading_path="")],
        [[0.0, 1.0, 0.0]],
        "text-embed-test",
        parser_version="v2",
    )
    sqlite.replace_binding_fts(
        "kb-1",
        "f-active-v2",
        active_hash,
        "finance.txt",
        "finance.txt",
        [ChunkItem(chunk_index=0, content="旧版v2正常保留文档：季度财务汇总", page_no=None, heading_path="")],
        vector_ready=True,
        event_version=2,
        parser_version="v2",
        binding_audit_version=0,
    )
    await vec.upsert_binding(
        "kb-1",
        "f-active-v2",
        active_hash,
        "finance.txt",
        "finance.txt",
        [ChunkItem(chunk_index=0, content="旧版v2正常保留文档：季度财务汇总", page_no=None, heading_path="")],
        [[1.0, 0.0, 0.0]],
        "text-embed-test",
        parser_version="v2",
    )

    # 权限复核完成前，存量 v2 记录一律不可检索
    assert await qa.hybrid_search("绝密裁员", ["kb-1"], top_k=5) == ([], "HYBRID")
    assert await qa.hybrid_search("季度财务汇总", ["kb-1"], top_k=5) == ([], "HYBRID")

    filehub = StubFileHubClient(
        {"f-unbound-v2": unbound_bytes, "f-active-v2": active_bytes},
        binding_states={
            ("kb-1", "f-unbound-v2"): {"active": False},
            ("kb-1", "f-active-v2"): {
                "active": True,
                "fileHash": active_hash,
                "fileName": "finance.txt",
                "relativePath": "finance.txt",
            },
        },
    )
    ingest = IngestService(settings, sqlite, vec, filehub, llm)  # type: ignore[arg-type]
    assert await ingest.rebuild_outdated_bindings(limit=10) == 2

    # 已解绑的存量 v2 记录被彻底清除，有效绑定经 Java 确认后恢复检索
    assert sqlite.list_outdated_parser_bindings(settings.parser_version) == []
    assert sqlite.get_binding_chunks("kb-1", "f-unbound-v2") == []
    assert await qa.hybrid_search("绝密裁员", ["kb-1"], top_k=5) == ([], "HYBRID")
    active_hits, _ = await qa.hybrid_search("季度财务汇总", ["kb-1"], top_k=5)
    assert len(active_hits) == 1
    assert active_hits[0].fileId == "f-active-v2"
    sqlite.close()


@pytest.mark.asyncio
async def test_startup_replay_requires_current_binding_before_publishing_cached_chunks():
    settings = Settings(
        sqlite_path=":memory:", rag_internal_secret="test",
        embedding_base_url="http://mock/v1", embedding_model="test-model",
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite)
    kb_id, file_id = "team", "notes"
    content = b"meeting notes"
    file_hash = hashlib.sha256(content).hexdigest()
    chunks = [ChunkItem(chunk_index=0, content=content.decode(), page_no=None, heading_path="")]
    sqlite.replace_binding_fts(
        kb_id, file_id, file_hash, "notes.txt", "", chunks, vector_ready=True,
        event_version=1, parser_version="v2", binding_audit_version=0,
    )
    sqlite.put_cached_chunks(file_hash, "v2", chunks)
    await vec.upsert_binding(kb_id, file_id, file_hash, "notes.txt", "", chunks, [[1.0]], "test-model")
    event = RagEventItem(
        id=2, eventType="BINDING_UPSERT", kbId=kb_id, fileId=file_id,
        fileHash=file_hash, payload={"fileName": "notes.txt"},
    )
    filehub = StubFileHubClient(
        {file_id: content}, events=[event.model_dump()],
        binding_states={(kb_id, file_id): RuntimeError("Java temporarily unavailable")},
    )
    llm = FlakyLlmClient(settings)
    ingest = IngestService(settings, sqlite, vec, filehub, llm)

    # 启动先补拉再迁移。Java 不可达时，游标留在原位，两个索引仍不可检索。
    assert await ingest.pull_missed_events_once() == 0
    assert sqlite.get_last_event_id() == 0
    assert sqlite.search_fts("meeting", [kb_id]) == []
    assert await vec.search([1.0], [kb_id], 5, "test-model") == []

    filehub.binding_states[(kb_id, file_id)] = {"active": False}
    assert await ingest.pull_missed_events_once() == 1
    assert sqlite.get_last_event_id() == 2
    assert sqlite.get_binding_effective_version(kb_id, file_id) == (2, True)
    assert sqlite.search_fts("meeting", [kb_id]) == []
    assert await vec.search([1.0], [kb_id], 5, "test-model") == []
    assert await ingest.rebuild_outdated_bindings() == 0
    assert await ingest.process_event(event) == "STALE"
    assert filehub.download_calls == llm.embed_calls == 0

    # 重新绑定后，更高版本的真实事件仍能发布同一内容。
    filehub.binding_states[(kb_id, file_id)] = {"active": True, "fileHash": file_hash}
    assert await ingest.process_event(event.model_copy(update={"id": 3})) == "READY"
    assert sqlite.search_fts("meeting", [kb_id])[0]["file_id"] == file_id
    sqlite.close()
