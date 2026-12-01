import hashlib
import io
import json
import zipfile
from fastapi.testclient import TestClient
import httpx
from openpyxl import Workbook
from pydantic import ValidationError
import pytest

from app.chunker import ChunkItem
from app.clients.filehub import FileHubClient
from app.clients.llm import LlmClient
from app.config import Settings
from app.errors import PermanentIngestError
from app.ingest import IngestService
from app.main import create_app
from app.models import (
    ChatHistoryItem,
    ChatStreamRequest,
    RagEventItem,
    RagEventsBatchRequest,
    SearchRequest,
)
from app.parsers import detect_parser_type, parse_document
from app.parsers.xlsx import XlsxParser
from app.qa import GENERIC_QA_ERROR, REFUSAL_MARKER
from app.store.sqlite_store import SqliteStore, build_fts_query
from app.store.vector_store import LocalSqliteVectorStore, QdrantHttpVectorStore


class _StubFileHub:
    def __init__(
        self,
        content_map: dict[str, bytes | Exception],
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
        raw = self.content_map[file_id]
        assert isinstance(raw, bytes)
        return {"active": True, "fileHash": hashlib.sha256(raw).hexdigest()}

    async def report_index_status(self, **kwargs):
        self.reports.append(kwargs)


@pytest.mark.asyncio
async def test_poison_pill_event_advances_cursor_and_does_not_block_acl_remove():
    """H6: 永久性文档损坏事件上报 FAILED 并推进游标，不阻塞后续 ACL 删除事件。"""
    settings = Settings(
        sqlite_path=":memory:",
        filehub_base_url="http://filehub:8081",
        rag_internal_secret="strong-secret-001",
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite)

    good_bytes = "敏感项目预算：禁止外泄".encode("utf-8")
    good_hash = hashlib.sha256(good_bytes).hexdigest()
    # 损坏的 DOCX（非法 ZIP）会触发 PermanentIngestError
    corrupt_docx = b"not-a-valid-zip-binary-payload"
    corrupt_hash = hashlib.sha256(corrupt_docx).hexdigest()

    sqlite.replace_binding_fts(
        "kb-1",
        "f-secret",
        good_hash,
        "secret.txt",
        "secret.txt",
        [ChunkItem(chunk_index=0, content="敏感项目预算：禁止外泄", page_no=None, heading_path="")],
        vector_ready=False,
        event_version=1,
    )
    sqlite.set_last_event_id(1)

    events = [
        {
            "id": 2,
            "eventType": "BINDING_UPSERT",
            "kbId": "kb-1",
            "fileId": "f-bad",
            "fileHash": corrupt_hash,
            "payload": {"fileId": "f-bad", "fileHash": corrupt_hash, "fileName": "broken.docx", "relativePath": "broken.docx"},
        },
        {
            "id": 3,
            "eventType": "BINDING_REMOVE",
            "kbId": "kb-1",
            "fileId": "f-secret",
            "fileHash": good_hash,
            "payload": {},
        },
    ]
    filehub = _StubFileHub({"f-bad": corrupt_docx}, events=events)
    llm = LlmClient(settings)
    ingest = IngestService(settings, sqlite, vec, filehub, llm)  # type: ignore[arg-type]

    processed = await ingest.pull_missed_events_once()
    assert processed == 2
    assert sqlite.get_last_event_id() == 3
    assert any(r["file_id"] == "f-bad" and r["index_status"] == "FAILED" for r in filehub.reports)
    # 后续 ACL 删除事件必须顺利执行，绝不能被前一条坏文档卡死
    assert sqlite.search_fts("敏感项目预算", ["kb-1"], top_k=5) == []


@pytest.mark.asyncio
async def test_transient_event_auto_skips_after_max_retries():
    """H6: 单个临时故障事件超过最大重试次数后自动跳过并推进游标。"""
    settings = Settings(
        sqlite_path=":memory:",
        filehub_base_url="http://filehub:8081",
        rag_internal_secret="strong-secret-002",
        max_event_retries=3,
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite)
    events = [
        {
            "id": 10,
            "eventType": "BINDING_UPSERT",
            "kbId": "kb-1",
            "fileId": "f-flaky",
            "fileHash": "a" * 64,
            "payload": {"fileId": "f-flaky", "fileHash": "a" * 64, "fileName": "a.txt"},
        }
    ]
    filehub = _StubFileHub(
        {},
        events=events,
        binding_states={("kb-1", "f-flaky"): RuntimeError("upstream 503")},
    )
    ingest = IngestService(settings, sqlite, vec, filehub, LlmClient(settings))  # type: ignore[arg-type]

    assert await ingest.pull_missed_events_once() == 0
    assert sqlite.get_last_event_id() == 0
    assert await ingest.pull_missed_events_once() == 0
    assert sqlite.get_last_event_id() == 0
    # 第 3 次达到阈值，自动跳过并推进游标
    assert await ingest.pull_missed_events_once() == 1
    assert sqlite.get_last_event_id() == 10


@pytest.mark.asyncio
async def test_content_chunks_cache_isolates_parser_type_and_never_caches_empty():
    """H7: 缓存键按 parser_type 与切分参数隔离，且空解析结果绝不写入 content_chunks_cache。"""
    assert detect_parser_type("notes.MD") == "markdown"
    assert detect_parser_type("notes.txt") == "text"
    assert detect_parser_type("spec.PDF") == "pdf"
    assert detect_parser_type("doc.docx") == "docx"
    assert detect_parser_type("sheet.xlsx") == "xlsx"
    assert detect_parser_type("deck.pptx") == "pptx"

    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite)
    md_bytes = "# 标题一\n核心条款内容".encode("utf-8")
    md_hash = hashlib.sha256(md_bytes).hexdigest()
    empty_bytes = b"   \n\t  "
    empty_hash = hashlib.sha256(empty_bytes).hexdigest()

    filehub = _StubFileHub({"f-md": md_bytes, "f-txt": md_bytes, "f-empty": empty_bytes})
    settings = Settings(sqlite_path=":memory:", chunk_size=600, chunk_overlap=100)
    ingest = IngestService(settings, sqlite, vec, filehub, LlmClient(settings))  # type: ignore[arg-type]

    # 同哈希先作为 .txt 入库，再作为 .md 入库，必须各自按不同解析器缓存（.md 提取 heading_path）
    assert (
        await ingest.process_event(
            RagEventItem(
                id=1,
                eventType="BINDING_UPSERT",
                kbId="kb-1",
                fileId="f-txt",
                fileHash=md_hash,
                payload={"fileId": "f-txt", "fileHash": md_hash, "fileName": "same.txt"},
            )
        )
        == "FTS_ONLY"
    )
    assert (
        await ingest.process_event(
            RagEventItem(
                id=2,
                eventType="BINDING_UPSERT",
                kbId="kb-2",
                fileId="f-md",
                fileHash=md_hash,
                payload={"fileId": "f-md", "fileHash": md_hash, "fileName": "same.md"},
            )
        )
        == "FTS_ONLY"
    )
    assert filehub.download_calls == 2
    txt_chunks = sqlite.get_binding_chunks("kb-1", "f-txt")
    md_chunks = sqlite.get_binding_chunks("kb-2", "f-md")
    assert txt_chunks[0].heading_path == ""
    assert md_chunks[0].heading_path == "标题一"

    # 不同 chunk_size 也不应复用同一缓存
    assert (
        sqlite.get_cached_chunks(md_hash, "v2", parser_type="markdown", chunk_size=300, chunk_overlap=50)
        is None
    )

    # 空解析结果绝不写入 content_chunks_cache
    status_empty = await ingest.process_event(
        RagEventItem(
            id=3,
            eventType="BINDING_UPSERT",
            kbId="kb-1",
            fileId="f-empty",
            fileHash=empty_hash,
            payload={"fileId": "f-empty", "fileHash": empty_hash, "fileName": "blank.txt"},
        )
    )
    assert status_empty == "SKIPPED"
    assert (
        sqlite.get_cached_chunks(empty_hash, "v2", parser_type="text", chunk_size=600, chunk_overlap=100)
        is None
    )
    row_cnt = sqlite._conn.execute(
        "SELECT COUNT(*) AS c FROM content_chunks_cache WHERE file_hash = ?", (empty_hash,)
    ).fetchone()["c"]
    assert row_cnt == 0


def test_sqlite_pragmas_and_transaction_rollback():
    """H8: SQLite busy_timeout/synchronous 配置生效，且事务中途异常完整回滚不留撕裂状态。"""
    sqlite = SqliteStore(":memory:")
    busy = sqlite._conn.execute("PRAGMA busy_timeout").fetchone()[0]
    sync = sqlite._conn.execute("PRAGMA synchronous").fetchone()[0]
    assert busy == 5000
    assert sync == 1  # NORMAL

    sqlite.replace_binding_fts(
        "kb-1",
        "f-1",
        "h" * 64,
        "keep.txt",
        "keep.txt",
        [ChunkItem(chunk_index=0, content="原始完整内容", page_no=None, heading_path="")],
        vector_ready=False,
    )
    with pytest.raises(RuntimeError, match="boom"):
        with sqlite.transaction() as conn:
            conn.execute("DELETE FROM binding_chunks WHERE kb_id = ? AND file_id = ?", ("kb-1", "f-1"))
            conn.execute("DELETE FROM fts_chunks WHERE kb_id = ? AND file_id = ?", ("kb-1", "f-1"))
            raise RuntimeError("boom")

    # 事务回滚后原数据必须完好无损
    assert len(sqlite.get_binding_chunks("kb-1", "f-1")) == 1
    assert len(sqlite.search_fts("原始完整内容", ["kb-1"], top_k=5)) == 1


def test_zip_bomb_and_xxe_and_binary_text_rejected():
    """H10: 拦截 ZIP 炸弹、XML 实体声明、以及含 NUL 字节的二进制伪文本。"""
    # 1. 高压缩比 ZIP 炸弹（5MB 零字节压缩后仅数 KB）
    bomb_buf = io.BytesIO()
    with zipfile.ZipFile(bomb_buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("word/document.xml", b"A" * (5 * 1024 * 1024))
    with pytest.raises(PermanentIngestError, match="压缩比"):
        parse_document(bomb_buf.getvalue(), "bomb.docx")

    # 2. 条目数量超限 ZIP
    many_buf = io.BytesIO()
    with zipfile.ZipFile(many_buf, "w", compression=zipfile.ZIP_STORED) as zf:
        for i in range(2005):
            zf.writestr(f"e/{i}.txt", b"x")
    with pytest.raises(PermanentIngestError, match="条目数量"):
        parse_document(many_buf.getvalue(), "many.pptx")

    # 3. 含 <!ENTITY 的 XML 炸弹/XXE
    xxe_buf = io.BytesIO()
    with zipfile.ZipFile(xxe_buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr(
            "xl/workbook.xml",
            b'<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><root/>',
        )
    with pytest.raises(PermanentIngestError, match="DTD/ENTITY"):
        parse_document(xxe_buf.getvalue(), "xxe.xlsx")

    # 4. 含 NUL 字节的二进制文件伪装为 .txt
    with pytest.raises(PermanentIngestError, match="NUL"):
        parse_document(b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR", "image.txt")


def test_sparse_xlsx_truncation():
    """H10: 稀疏 XLSX 行/列/非空单元格超限时安全截断，不发生内存爆炸。"""
    wb = Workbook()
    ws = wb.active
    ws.title = "Sparse"
    for r in range(1, 30):
        for c in range(1, 15):
            ws.cell(row=r, column=c, value=f"R{r}C{c}")
    # 稀疏远端单元格
    ws.cell(row=2000, column=500, value="FAR_CELL")
    buf = io.BytesIO()
    wb.save(buf)

    parser = XlsxParser()
    parser.max_rows_per_sheet = 10
    parser.max_cols_per_row = 5
    parser.max_non_empty_cells = 35
    segs = parser.parse(buf.getvalue(), "sparse.xlsx")
    assert len(segs) == 1
    lines = segs[0].text.splitlines()
    # 最多 35 个非空单元格、每行 5 列 -> 最多 7 行，且远端单元格被截断
    assert len(lines) == 7
    assert "FAR_CELL" not in segs[0].text
    assert "R1C6" not in segs[0].text


@pytest.mark.asyncio
async def test_filehub_client_streaming_limit_and_url_quoting():
    """H10 & M7: 流式下载强制单文件体积上限，且所有路径参数经过 URL 编码。"""
    captured_paths: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        captured_paths.append(request.url.raw_path.decode("ascii"))
        if request.url.path.endswith("/content"):
            return httpx.Response(200, content=b"x" * 2048)
        return httpx.Response(200, json={"code": 0, "data": {"active": True, "fileHash": "a" * 64}})

    settings = Settings(
        sqlite_path=":memory:",
        filehub_base_url="http://filehub:8081",
        rag_internal_secret="sec-xyz",
        max_index_file_bytes=1024,
    )
    client = FileHubClient(settings, transport=httpx.MockTransport(handler))

    with pytest.raises(PermanentIngestError, match="上限"):
        await client.download_file("file/../id#1")
    assert "/api/internal/rag/files/file%2F..%2Fid%231/content" in captured_paths

    state = await client.get_binding_state("kb/1", "f?2")
    assert state["active"] is True
    assert "/api/internal/rag/bindings/kb%2F1/f%3F2" in captured_paths


@pytest.mark.asyncio
async def test_qdrant_batches_64_points_and_skips_preflight_get_on_search():
    """M9: Qdrant upsert 按 64 条分批，search 不额外预发 GET 并在 404 时平滑返回空。"""
    put_sizes: list[int] = []
    get_collection_calls = 0

    def handler(request: httpx.Request) -> httpx.Response:
        nonlocal get_collection_calls
        if request.method == "GET" and request.url.path.startswith("/collections/filehub_"):
            get_collection_calls += 1
            return httpx.Response(200, json={"result": {"status": "green"}})
        if request.method == "POST" and request.url.path.endswith("/points/delete"):
            return httpx.Response(200, json={"result": {"status": "completed"}})
        if request.method == "PUT" and request.url.path.endswith("/points"):
            body = json.loads(request.content.decode("utf-8"))
            put_sizes.append(len(body["points"]))
            return httpx.Response(200, json={"result": {"status": "completed"}})
        if request.method == "POST" and request.url.path.endswith("/points/search"):
            return httpx.Response(404)
        return httpx.Response(404)

    store = QdrantHttpVectorStore("http://qdrant:6333", transport=httpx.MockTransport(handler))
    chunks = [ChunkItem(chunk_index=i, content=f"c{i}", page_no=1, heading_path="") for i in range(130)]
    vecs = [[1.0, 0.0, 0.0] for _ in range(130)]
    await store.upsert_binding("kb-1", "f-1", "h" * 64, "a.txt", "a.txt", chunks, vecs, "bge-m3")
    assert put_sizes == [64, 64, 2]

    get_before = get_collection_calls
    hits = await store.search([1.0, 0.0, 0.0], ["kb-1"], 5, "bge-m3")
    assert hits == []
    assert get_collection_calls == get_before


@pytest.mark.asyncio
async def test_fts_only_downgrade_clears_stale_vectors_and_embed_mismatch_fails():
    """M9: 覆盖更新降级 FTS_ONLY 时清理旧版向量；Embedding 长度不匹配抛异常不写缓存。"""
    settings = Settings(
        sqlite_path=":memory:",
        embedding_base_url="http://mock/v1",
        embedding_model="embed-v1",
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite)

    v1_bytes = "旧版机密方案：火星基地".encode("utf-8")
    v2_bytes = "新版公开说明：地球办公".encode("utf-8")
    h1, h2 = hashlib.sha256(v1_bytes).hexdigest(), hashlib.sha256(v2_bytes).hexdigest()

    filehub = _StubFileHub({"f1": v1_bytes})

    class _ToggleLlm(LlmClient):
        def __init__(self, cfg: Settings) -> None:
            super().__init__(cfg)
            self.fail = False

        async def embed_texts(self, texts: list[str]) -> list[list[float]]:
            if self.fail:
                raise RuntimeError("embed down")
            return [[1.0, 0.0, 0.0] for _ in texts]

    llm = _ToggleLlm(settings)
    ingest = IngestService(settings, sqlite, vec, filehub, llm)  # type: ignore[arg-type]

    assert (
        await ingest.process_event(
            RagEventItem(
                id=1,
                eventType="BINDING_UPSERT",
                kbId="kb-1",
                fileId="f1",
                fileHash=h1,
                payload={"fileId": "f1", "fileHash": h1, "fileName": "plan.txt"},
            )
        )
        == "READY"
    )
    assert len(await vec.search([1.0, 0.0, 0.0], ["kb-1"], 5, "embed-v1")) == 1

    # 覆盖更新时 Embedding 故障降级 FTS_ONLY，必须清空旧向量
    filehub.content_map["f1"] = v2_bytes
    llm.fail = True
    assert (
        await ingest.process_event(
            RagEventItem(
                id=2,
                eventType="BINDING_UPSERT",
                kbId="kb-1",
                fileId="f1",
                fileHash=h2,
                payload={"fileId": "f1", "fileHash": h2, "fileName": "plan.txt"},
            )
        )
        == "FTS_ONLY"
    )
    assert sqlite._conn.execute("SELECT COUNT(*) FROM local_vectors WHERE kb_id='kb-1' AND file_id='f1'").fetchone()[0] == 0

    # LlmClient.embed_texts 返回条数不匹配时抛错
    def bad_embed_handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"data": [{"index": 0, "embedding": [0.1, 0.2]}]})

    strict_llm = LlmClient(settings, transport=httpx.MockTransport(bad_embed_handler))
    with pytest.raises(RuntimeError, match="不匹配"):
        await strict_llm.embed_texts(["a", "b"])


@pytest.mark.asyncio
async def test_backfill_continues_past_single_file_error():
    """M9: backfill 单文件非连通性异常记录退避并继续处理后续文件，避免队头阻塞。"""
    settings = Settings(
        sqlite_path=":memory:",
        embedding_base_url="http://mock/v1",
        embedding_model="embed-v1",
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite)
    sqlite.replace_binding_fts(
        "kb-1", "f-bad", "1" * 64, "bad.txt", "bad.txt",
        [ChunkItem(chunk_index=0, content="POISON_EMBED", page_no=None, heading_path="")],
        vector_ready=False, event_version=1,
    )
    sqlite.replace_binding_fts(
        "kb-1", "f-good", "2" * 64, "good.txt", "good.txt",
        [ChunkItem(chunk_index=0, content="NORMAL_EMBED", page_no=None, heading_path="")],
        vector_ready=False, event_version=2,
    )

    class _SelectiveLlm(LlmClient):
        async def embed_texts(self, texts: list[str]) -> list[list[float]]:
            if any("POISON_EMBED" in t for t in texts):
                raise RuntimeError("HTTP 400 token overflow")
            return [[1.0, 0.0, 0.0] for _ in texts]

    ingest = IngestService(settings, sqlite, vec, _StubFileHub({}), _SelectiveLlm(settings))  # type: ignore[arg-type]
    upgraded = await ingest.backfill_pending_vectors(limit=10)
    assert upgraded == 1
    row_good = sqlite._conn.execute(
        "SELECT vector_ready FROM binding_meta WHERE kb_id='kb-1' AND file_id='f-good'"
    ).fetchone()
    row_bad = sqlite._conn.execute(
        "SELECT vector_ready, backfill_attempts FROM binding_meta WHERE kb_id='kb-1' AND file_id='f-bad'"
    ).fetchone()
    assert row_good["vector_ready"] == 1
    assert row_bad["vector_ready"] == 0
    assert row_bad["backfill_attempts"] == 1


def test_auth_rejects_whitespace_and_placeholder_secret_and_models_validate_bounds():
    """M7 & M10: 空白/占位密钥返回 403，Pydantic 边界与队列 503 反压生效。"""
    for bad in ("   ", "change-me-local-secret"):
        app = create_app(
            Settings(sqlite_path=":memory:", rag_internal_secret=bad, disable_background_tasks=True)
        )
        with TestClient(app) as client:
            res = client.post(
                "/internal/search",
                headers={"X-Rag-Internal-Secret": bad},
                json={"query": "test", "kb_ids": ["kb-1"]},
            )
            assert res.status_code == 403

    with pytest.raises(ValidationError):
        SearchRequest(query="hi", top_k=0)
    with pytest.raises(ValidationError):
        SearchRequest(query="hi", top_k=51)
    with pytest.raises(ValidationError):
        SearchRequest(query="x" * 8001)
    with pytest.raises(ValidationError):
        SearchRequest(query="hi", kb_ids=[f"k{i}" for i in range(51)])
    with pytest.raises(ValidationError):
        ChatStreamRequest(query="hi", history=[ChatHistoryItem(role="user", content="a")] * 21)
    with pytest.raises(ValidationError):
        RagEventsBatchRequest(
            events=[RagEventItem(eventType="BINDING_REMOVE", kbId="kb")] * 201
        )


def test_qa_sanitizes_errors_strips_midstream_refusal_and_closes_stream():
    """M8: 检索/模型异常对外脱敏、中段拒答标记被清理、提前拒答时关闭上游流。"""
    app = create_app(
        Settings(sqlite_path=":memory:", rag_internal_secret="sec-ok", disable_background_tasks=True)
    )
    stream_closed = False

    async def early_refusal_stream(messages):
        nonlocal stream_closed
        try:
            yield "[[NO_ANSWER]]"
            yield "不应该被读取的后续数据"
        finally:
            stream_closed = True

    app.state.llm.chat_configured = lambda: True  # type: ignore[method-assign]
    app.state.llm.stream_chat = early_refusal_stream  # type: ignore[method-assign]

    with TestClient(app) as client:
        app.state.sqlite.replace_binding_fts(
            "kb-1", "f-1", "h" * 64, "doc.txt", "doc.txt",
            [ChunkItem(chunk_index=0, content="产品支持离线部署模式。", page_no=None, heading_path="")],
            vector_ready=False,
        )
        with client.stream(
            "POST",
            "/internal/chat/stream",
            headers={"X-Rag-Internal-Secret": "sec-ok"},
            json={"query": "支持离线部署吗", "kb_ids": ["kb-1"]},
        ) as resp:
            _ = "".join(resp.iter_text())
        assert stream_closed is True

        # 中段拆分出现 [[NO_ANSWER]] 时不泄露控制标记
        async def midstream_marker(messages):
            yield "根据资料 [1]，支持离线部署"
            yield " [[NO_"
            yield "ANSWER]]。"

        app.state.llm.stream_chat = midstream_marker  # type: ignore[method-assign]
        with client.stream(
            "POST",
            "/internal/chat/stream",
            headers={"X-Rag-Internal-Secret": "sec-ok"},
            json={"query": "支持离线部署吗", "kb_ids": ["kb-1"]},
        ) as resp:
            body = "".join(resp.iter_text())
        assert REFUSAL_MARKER not in body
        assert "支持离线部署" in body

        # hybrid_search 内部抛出带内网地址的异常时，SSE error 事件必须脱敏
        async def broken_search(*args, **kwargs):
            raise RuntimeError("Connection failed to http://10.0.0.88:6333/internal-secret")

        app.state.qa.hybrid_search = broken_search  # type: ignore[method-assign]
        with client.stream(
            "POST",
            "/internal/chat/stream",
            headers={"X-Rag-Internal-Secret": "sec-ok"},
            json={"query": "任何问题", "kb_ids": ["kb-1"]},
        ) as resp:
            err_body = "".join(resp.iter_text())
        assert "10.0.0.88" not in err_body
        assert "internal-secret" not in err_body
        assert GENERIC_QA_ERROR in err_body


def test_fts_max_terms_and_single_cjk_char_search():
    """L1: build_fts_query 内层循环严守 max_terms，且中文单字查询能命中对应文档。"""
    long_cn = "".join(chr(0x4E00 + i) for i in range(100))
    expr = build_fts_query(long_cn, max_terms=10)
    assert len(expr.split(" OR ")) == 10

    sqlite = SqliteStore(":memory:")
    sqlite.replace_binding_fts(
        "kb-1",
        "f-tax",
        "t" * 64,
        "tax.txt",
        "tax.txt",
        [ChunkItem(chunk_index=0, content="企业增值税率调整说明。", page_no=None, heading_path="")],
        vector_ready=False,
    )
    hits = sqlite.search_fts("税", ["kb-1"], top_k=5)
    assert len(hits) == 1
    assert hits[0]["file_id"] == "f-tax"


@pytest.mark.asyncio
async def test_events_endpoint_returns_503_when_queue_full():
    """M10: 事件队列满载时返回 503 反压。"""
    import asyncio

    app = create_app(
        Settings(sqlite_path=":memory:", rag_internal_secret="sec-ok", disable_background_tasks=False)
    )
    app.state.ingest._queue = asyncio.Queue(maxsize=2)
    # 预填满队列，绕过后台 worker 直接校验 enqueue_events 与 HTTP 503
    await app.state.ingest.enqueue_events(
        [
            RagEventItem(eventType="BINDING_REMOVE", kbId="kb-1"),
            RagEventItem(eventType="BINDING_REMOVE", kbId="kb-1"),
        ]
    )
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        resp = await client.post(
            "/internal/events",
            headers={"X-Rag-Internal-Secret": "sec-ok"},
            json={"events": [{"eventType": "BINDING_REMOVE", "kbId": "kb-1"}]},
        )
    assert resp.status_code == 503
    await app.state.http_client.aclose()
    app.state.sqlite.close()
