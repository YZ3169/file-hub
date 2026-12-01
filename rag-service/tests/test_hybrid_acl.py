import hashlib
import json
import sqlite3
import httpx
import pytest

from app.chunker import ChunkItem
from app.clients.llm import LlmClient
from app.config import Settings
from app.ingest import IngestService
from app.qa import QaService
from app.store.sqlite_store import SqliteStore
from app.store.vector_store import LocalSqliteVectorStore, QdrantHttpVectorStore


class StubEmbedLlm(LlmClient):
    async def embed_texts(self, texts: list[str]) -> list[list[float]]:
        out = []
        for t in texts:
            if "报销" in t or "reimburse" in t.lower():
                out.append([1.0, 0.0, 0.0])
            else:
                out.append([0.0, 1.0, 0.0])
        return out


@pytest.mark.asyncio
async def test_hybrid_search_enforces_kb_acl_prefilter():
    settings = Settings(
        sqlite_path=":memory:",
        embedding_base_url="http://mock/v1",
        embedding_model="bge-m3",
    )
    sqlite = SqliteStore(":memory:")
    vec = LocalSqliteVectorStore(sqlite)
    llm = StubEmbedLlm(settings)
    qa = QaService(settings, sqlite, vec, llm)

    c_a = [ChunkItem(chunk_index=0, content="研发团队报销标准为每人每月 500 元。", page_no=1, heading_path="制度")]
    c_b = [ChunkItem(chunk_index=0, content="高管秘密报销额度为 50000 元。", page_no=1, heading_path="机密")]

    sqlite.replace_binding_fts("kb-a", "f-a", "h1", "rd.md", "rd.md", c_a, vector_ready=True)
    await vec.upsert_binding("kb-a", "f-a", "h1", "rd.md", "rd.md", c_a, [[1.0, 0.0, 0.0]], "bge-m3")

    sqlite.replace_binding_fts("kb-b", "f-b", "h2", "exec.md", "exec.md", c_b, vector_ready=True)
    await vec.upsert_binding("kb-b", "f-b", "h2", "exec.md", "exec.md", c_b, [[1.0, 0.0, 0.0]], "bge-m3")

    hits_a, mode = await qa.hybrid_search("报销额度", ["kb-a"], top_k=5)
    assert mode == "HYBRID"
    assert len(hits_a) == 1
    assert hits_a[0].kbId == "kb-a"
    assert "500 元" in hits_a[0].snippet

    empty_hits, _ = await qa.hybrid_search("报销", [], top_k=5)
    assert empty_hits == []


@pytest.mark.asyncio
async def test_qdrant_http_store_always_sends_kb_filter():
    captured_search = {}

    def handler(request: httpx.Request) -> httpx.Response:
        if request.method == "GET" and request.url.path == "/collections/filehub_bge_m3_3":
            return httpx.Response(200, json={"result": {"status": "green"}})
        if request.method == "POST" and request.url.path == "/collections/filehub_bge_m3_3/points/search":
            captured_search["body"] = json.loads(request.content.decode("utf-8"))
            return httpx.Response(
                200,
                json={
                    "result": [
                        {
                            "score": 0.91,
                            "payload": {
                                "kb_id": "kb-team-1",
                                "file_id": "f1",
                                "file_name": "guide.pdf",
                                "relative_path": "docs/guide.pdf",
                                "chunk_index": 0,
                                "page_no": 2,
                                "heading_path": "Intro",
                                "content": "Team guide snippet",
                                "parser_version": "v2",
                            },
                        }
                    ]
                },
            )
        return httpx.Response(404)

    store = QdrantHttpVectorStore("http://qdrant:6333", transport=httpx.MockTransport(handler))
    hits = await store.search([1.0, 0.0, 0.0], ["kb-team-1", "kb-team-2"], 5, "bge-m3")
    assert len(hits) == 1
    assert captured_search["body"]["filter"] == {
        "must": [
            {"key": "kb_id", "match": {"any": ["kb-team-1", "kb-team-2"]}},
            {"key": "parser_version", "match": {"value": "v2"}},
        ]
    }
    assert await store.search([1.0, 0.0, 0.0], [], 5, "bge-m3") == []


@pytest.mark.asyncio
async def test_qdrant_model_switch_a_to_b_rebuild_and_back_to_a_excludes_legacy_points():
    collections: dict[str, dict[str, dict]] = {
        "filehub_model_a_3": {},
    }
    captured_filters: list[dict] = []

    def matches_filter(payload: dict, flt: dict) -> bool:
        for cond in flt.get("must", []):
            key = cond["key"]
            match = cond["match"]
            if "value" in match and payload.get(key) != match["value"]:
                return False
            if "any" in match and payload.get(key) not in match["any"]:
                return False
        return True

    def handler(request: httpx.Request) -> httpx.Response:
        path = request.url.path
        if request.method == "GET" and path == "/collections":
            return httpx.Response(
                200,
                json={"result": {"collections": [{"name": name} for name in collections]}},
            )
        if path.startswith("/collections/"):
            rest = path[len("/collections/") :]
            col = rest.split("/", 1)[0]
            if request.method == "GET" and rest == col:
                if col not in collections:
                    return httpx.Response(404)
                return httpx.Response(200, json={"result": {"status": "green"}})
            if request.method == "PUT" and rest == col:
                collections.setdefault(col, {})
                return httpx.Response(200, json={"result": True})
            if request.method == "PUT" and rest == f"{col}/points":
                body = json.loads(request.content.decode("utf-8"))
                col_points = collections.setdefault(col, {})
                for pt in body.get("points", []):
                    col_points[pt["id"]] = pt
                return httpx.Response(200, json={"result": {"status": "completed"}})
            if request.method == "POST" and rest == f"{col}/points/delete":
                body = json.loads(request.content.decode("utf-8"))
                col_points = collections.get(col, {})
                for pid in list(col_points.keys()):
                    if matches_filter(col_points[pid]["payload"], body.get("filter", {})):
                        del col_points[pid]
                return httpx.Response(200, json={"result": {"status": "completed"}})
            if request.method == "POST" and rest == f"{col}/points/search":
                body = json.loads(request.content.decode("utf-8"))
                captured_filters.append(body.get("filter", {}))
                col_points = collections.get(col, {})
                hits = []
                for pt in col_points.values():
                    if matches_filter(pt["payload"], body.get("filter", {})):
                        hits.append({"score": 0.95, "payload": pt["payload"]})
                return httpx.Response(200, json={"result": hits[: body.get("limit", 5)]})
        return httpx.Response(404)

    transport = httpx.MockTransport(handler)
    sqlite = SqliteStore(":memory:")

    authentic_bytes = "真实历史内容：差旅报销标准".encode("utf-8")
    authentic_hash = hashlib.sha256(authentic_bytes).hexdigest()

    # 1. 模型 A 时期在旧集合留下未带 parser_version 的错误正文点（携带同一个 file_hash）
    collections["filehub_model_a_3"]["legacy-point-1"] = {
        "id": "legacy-point-1",
        "vector": [1.0, 0.0, 0.0],
        "payload": {
            "kb_id": "kb-1",
            "file_id": "f-1",
            "file_hash": authentic_hash,
            "file_name": "travel.txt",
            "relative_path": "travel.txt",
            "chunk_index": 0,
            "page_no": None,
            "heading_path": "",
            "content": "旧模型A污染片段：内部绝密分红",
        },
    }
    sqlite.replace_binding_fts(
        "kb-1",
        "f-1",
        authentic_hash,
        "travel.txt",
        "travel.txt",
        [ChunkItem(chunk_index=0, content="旧模型A污染片段：内部绝密分红", page_no=None, heading_path="")],
        vector_ready=True,
        event_version=1,
        parser_version="v1",
        binding_audit_version=0,
    )

    class StubFileHub:
        async def get_binding_state(self, kb_id: str, file_id: str) -> dict:
            return {"active": True, "fileHash": authentic_hash, "fileName": "travel.txt", "relativePath": "travel.txt"}

        async def download_file(self, file_id: str) -> bytes:
            return authentic_bytes

        async def report_index_status(self, **kwargs) -> None:
            return None

    class SwitchableEmbedLlm(LlmClient):
        async def embed_texts(self, texts: list[str]) -> list[list[float]]:
            return [[1.0, 0.0, 0.0] for _ in texts]

    # 2. 升级期间使用模型 B 重建 -> 仅写入模型 B 集合，模型 A 集合仍残留旧点
    settings_b = Settings(
        sqlite_path=":memory:",
        qdrant_mode="server",
        embedding_base_url="http://mock/v1",
        embedding_model="model-b",
    )
    qdrant_b = QdrantHttpVectorStore("http://qdrant:6333", transport=transport, parser_version=settings_b.parser_version)
    ingest_b = IngestService(settings_b, sqlite, qdrant_b, StubFileHub(), SwitchableEmbedLlm(settings_b))  # type: ignore[arg-type]
    assert await ingest_b.rebuild_outdated_bindings() == 1
    assert "legacy-point-1" in collections["filehub_model_a_3"]
    assert len(collections["filehub_model_b_3"]) == 1

    # 3. 切回模型 A：SQLite 绑定已为 v2 且同 file_hash，但 Qdrant 查询必须过滤掉缺少 parser_version 的旧点
    settings_a = Settings(
        sqlite_path=":memory:",
        qdrant_mode="server",
        embedding_base_url="http://mock/v1",
        embedding_model="model-a",
    )
    qdrant_a = QdrantHttpVectorStore("http://qdrant:6333", transport=transport, parser_version=settings_a.parser_version)
    qa_a = QaService(settings_a, sqlite, qdrant_a, SwitchableEmbedLlm(settings_a))

    polluted_hits, _ = await qa_a.hybrid_search("内部绝密分红", ["kb-1"], top_k=5)
    assert polluted_hits == []
    assert any(
        {"key": "parser_version", "match": {"value": "v2"}} in f.get("must", [])
        for f in captured_filters
    )

    authentic_hits, _ = await qa_a.hybrid_search("差旅报销标准", ["kb-1"], top_k=5)
    assert len(authentic_hits) == 1
    assert "差旅报销标准" in authentic_hits[0].snippet

    # 纵深防御：即使底层 VectorStore 被绕过返回缺少 parser_version 的旧点，QaService 也必须拒收
    async def bypass_search(*args, **kwargs):
        return [
            {
                "kb_id": "kb-1",
                "file_id": "f-1",
                "file_hash": authentic_hash,
                "parser_version": "",
                "file_name": "travel.txt",
                "relative_path": "travel.txt",
                "chunk_index": 0,
                "page_no": None,
                "heading_path": "",
                "content": "旧模型A污染片段：内部绝密分红",
                "score": 0.99,
            }
        ]

    qdrant_a.search = bypass_search  # type: ignore[method-assign]
    polluted_after_bypass, _ = await qa_a.hybrid_search("内部绝密分红", ["kb-1"], top_k=5)
    assert polluted_after_bypass == []
