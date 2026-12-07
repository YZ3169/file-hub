import hashlib
import json

import httpx
from fastapi.testclient import TestClient

from app.chunker import ChunkItem
from app.config import Settings
from app.main import create_app


PATH = "/internal/chat/config"
HEADERS = {"X-Rag-Internal-Secret": "test-secret"}
CONFIG = {"baseUrl": "https://example.org/v1", "model": "demo", "apiKey": "demo-secret-key"}


def settings(tmp_path, **kwargs):
    return Settings(
        _env_file=None, sqlite_path=str(tmp_path / "rag.db"), rag_internal_secret="test-secret",
        disable_background_tasks=True, **kwargs,
    )


def test_save_effective_for_next_chat_and_persists_encrypted(tmp_path):
    defaults = settings(tmp_path, chat_model="", chat_base_url="", chat_api_key="")
    app = create_app(defaults)
    requests = []

    def upstream(request):
        requests.append(request)
        return httpx.Response(200, text='data: {"choices":[{"delta":{"content":"answer"}}]}\n\ndata: [DONE]\n\n')

    app.state.llm._transport = httpx.MockTransport(upstream)
    with TestClient(app) as client:
        for method in ("GET", "PUT", "DELETE"):
            assert client.request(method, PATH, json=CONFIG).status_code == 401
        client.headers.update(HEADERS)
        assert not client.get("/health").json()["chatConfigured"]
        resp = client.put(PATH, json=CONFIG)
        assert resp.json().items() >= dict(baseUrl=CONFIG["baseUrl"], model="demo", hasApiKey=True, overridden=True).items()
        assert "apiKey" not in resp.text
        assert CONFIG["apiKey"] not in app.state.sqlite.get_chat_config()
        assert CONFIG["apiKey"] not in client.get("/health").text
        assert client.get("/health").json()["chatConfigured"]
        app.state.sqlite.replace_binding_fts(
            "kb", "file", "a" * 64, "guide.md", "guide.md",
            [ChunkItem(0, "文件上传说明", None, "")], vector_ready=False,
        )
        chat = client.post("/internal/chat/stream", json={"query": "上传说明", "kb_ids": ["kb"]})
        assert "answer" in chat.text
        assert str(requests[0].url) == CONFIG["baseUrl"] + "/chat/completions"
        assert requests[0].headers["Authorization"] == "Bearer " + CONFIG["apiKey"]
        assert json.loads(requests[0].content)["model"] == "demo"

    with TestClient(create_app(defaults), headers=HEADERS) as client:
        assert client.get(PATH).json() == resp.json()
        assert client.get("/health").json()["chatModel"] == "demo"
        assert not client.delete(PATH).json()["overridden"]
        assert not client.get("/health").json()["chatConfigured"]
    with TestClient(create_app(defaults), headers=HEADERS) as client:
        assert not client.get(PATH).json()["hasApiKey"]


def test_keep_key_only_for_same_endpoint_and_reset_to_server_defaults(tmp_path):
    app = create_app(settings(tmp_path, chat_model="default", chat_base_url=CONFIG["baseUrl"],
                              chat_api_key="server-secret"))
    with TestClient(app, headers=HEADERS) as client:
        updated = {"baseUrl": CONFIG["baseUrl"] + "/", "model": "new"}
        assert client.put(PATH, json=updated).json()["hasApiKey"]
        assert app.state.llm.settings.chat_api_key == "server-secret"
        updated["baseUrl"] = "https://another.example/v1"
        assert client.put(PATH, json=updated).status_code == 409
        for bad in ("file:///tmp", "http://example.org", "https://u:p@example.org",
                    "https://example.org/?key=q", "http://[2606:4700:4700::1111]", "https://example.org:70000"):
            assert client.put(PATH, json={**CONFIG, "baseUrl": bad}).status_code == 400
        assert client.get(PATH).json()["baseUrl"] == CONFIG["baseUrl"]
        updated["baseUrl"] = "http://localhost:11434/v1/chat/completions"
        local = client.put(PATH, json=updated).json()
        assert not local["hasApiKey"]
        assert local["baseUrl"] == "http://localhost:11434/v1"
        assert client.delete(PATH).json()["model"] == "default"
        assert app.state.llm.settings.chat_api_key == "server-secret"


def test_rotated_secret_requires_explicit_reconfiguration(tmp_path):
    defaults = settings(tmp_path, chat_model="default", chat_base_url="http://localhost/v1")
    with TestClient(create_app(defaults), headers=HEADERS) as client:
        assert client.put(PATH, json=CONFIG).status_code == 200
    defaults.rag_internal_secret = "rotated"
    with TestClient(create_app(defaults), headers={"X-Rag-Internal-Secret": "rotated"}) as client:
        assert not client.get("/health").json()["chatConfigured"]
        assert client.delete(PATH).json()["model"] == "default"


def test_probes_use_synthetic_data_and_never_save_or_return_secrets(tmp_path):
    app = create_app(settings(tmp_path, chat_model="", embedding_model="", rerank_model=""))
    calls = []

    def respond(request):
        calls.append(request)
        if request.url.path.endswith("/embeddings"):
            return httpx.Response(200, json={"data": [{"embedding": [1, 2]}]})
        if request.url.path.endswith("/rerank"):
            return httpx.Response(200, json={"results": [{"index": 0, "relevance_score": 0.9}]})
        return httpx.Response(200, text='data: {"choices":[{"delta":{"content":"OK"}}]}\n\n')

    app.state.llm._transport = httpx.MockTransport(respond)
    with TestClient(app, headers=HEADERS) as client:
        for kind in ("chat", "embedding", "rerank"):
            r = client.post(PATH + "/test", json={**CONFIG, "kind": kind})
            assert r.status_code == 200 and CONFIG["apiKey"] not in r.text
        assert [r.url.path for r in calls] == ["/v1/chat/completions", "/v1/embeddings", "/v1/rerank"]
        assert not client.get(PATH).json()["overridden"]
        assert not app.state.sqlite.get_chat_config()
        app.state.llm._transport = httpx.MockTransport(lambda _: httpx.Response(401, text=CONFIG["apiKey"]))
        failure = client.post(PATH + "/test", json={**CONFIG, "kind": "embedding"})
        assert failure.status_code == 502 and CONFIG["apiKey"] not in failure.text


def test_private_mode_blocks_cloud_endpoints_and_tests_even_after_restart(tmp_path):
    cfg = settings(tmp_path, external_parser_url="https://parser.example", embedding_base_url="",
                   embedding_model="", rerank_model="")
    local = {"baseUrl": "http://localhost:11434/v1", "model": "demo", "privateMode": True}
    app = create_app(cfg)
    with TestClient(app, headers=HEADERS) as client:
        for kind in ("embedding", "rerank"):
            assert client.put(PATH, json={**local, kind: CONFIG}).status_code == 403
        for url in ("https://example.org", "http://169.254.169.254", "http://test.internal",
                    "http://127.0.0.1.example.com", "http://[2606:4700:4700::1111]"):
            assert client.put(PATH, json={**local, "baseUrl": url}).status_code == 403
        assert client.put(PATH, json=local).json()["privateMode"]
        assert client.put(PATH, json=CONFIG).status_code == 403
        with app.state.llm.operation():
            assert client.delete(PATH).status_code == 423
    app = create_app(cfg)
    calls = []
    app.state.llm._transport = httpx.MockTransport(lambda req: calls.append(req) or httpx.Response(
        307, headers={"Location": "https://example.org/redirect"}))
    with TestClient(app, headers=HEADERS) as client:
        assert client.get("/health").json()["privateMode"]
        assert client.post(PATH + "/test", json={**CONFIG, "kind": "chat"}).status_code == 403
        assert not calls
        assert client.post(PATH + "/test", json={**local, "kind": "chat"}).status_code == 502
        assert len(calls) == 1 and calls[0].url.host == "127.0.0.1"


def test_embedding_switch_invalidates_vectors_preserves_fts_and_scopes_keys(tmp_path):
    cfg = settings(tmp_path)
    app = create_app(cfg)
    with TestClient(app, headers=HEADERS) as client:
        data = {**CONFIG, "embedding": {**CONFIG, "apiKey": "embed-key"},
                "rerank": {**CONFIG, "model": "rank", "apiKey": "rank-key"}}
        result = client.put(PATH, json=data)
        assert result.status_code == 200 and "apiKey" not in result.text
        assert client.get("/health").json()["rerankModel"] == "rank"
        assert "rank-key" not in app.state.sqlite.get_chat_config()
        first_index = app.state.llm.embedding_index
        app.state.sqlite.replace_binding_fts("kb", "file", "b" * 64, "doc.txt", "doc.txt",
            [ChunkItem(0, "meeting notes", None, "")], vector_ready=True)
        data["embedding"].update(apiKey=None, baseUrl="https://another.example/v1")
        assert client.put(PATH, json=data).status_code == 409
        assert app.state.llm.embedding_index == first_index
        data["embedding"]["apiKey"] = "next-key"
        data["rerank"]["apiKey"] = None
        assert client.put(PATH, json=data).status_code == 200
        assert app.state.llm.settings.rerank_api_key == "rank-key"
        assert app.state.llm.embedding_index != first_index
        assert app.state.sqlite.search_fts("meeting", ["kb"])
        assert app.state.sqlite.list_pending_vector_bindings(limit=10)
        second_index = app.state.llm.embedding_index
    app = create_app(cfg)
    with TestClient(app, headers=HEADERS) as client:
        assert app.state.llm.embedding_index == second_index
        off = {"enabled": False, "baseUrl": "", "model": ""}
        assert client.put(PATH, json={**off, "embedding": off, "rerank": off, "privateMode": True}).status_code == 200
        assert not app.state.llm.embedding_configured() and not app.state.llm.rerank_configured()


def test_unchanged_default_embedding_preserves_vectors_and_suffix_keeps_key(tmp_path):
    cfg = settings(
        tmp_path,
        chat_base_url="https://example.org/v1/chat/completions",
        chat_model="old-chat",
        chat_api_key="chat-secret",
        embedding_base_url="https://embed.example/v1/embeddings",
        embedding_model="text-embedding-3-small",
        embedding_api_key="embed-secret",
    )
    app = create_app(cfg)
    with TestClient(app, headers=HEADERS) as client:
        assert app.state.llm.embedding_index == "text-embedding-3-small"
        app.state.sqlite.replace_binding_fts(
            "kb", "file", "c" * 64, "spec.md", "spec.md",
            [ChunkItem(0, "hello vector", None, "")], vector_ready=True,
        )
        # 仅修改对话模型且未改地址，同时携带未变的默认向量模型：两者都应保留原密钥且不失效已有向量。
        resp = client.put(
            PATH,
            json={
                "enabled": True,
                "baseUrl": "https://example.org/v1",
                "model": "new-chat",
                "apiKey": None,
                "embedding": {
                    "enabled": True,
                    "baseUrl": "https://embed.example/v1",
                    "model": "text-embedding-3-small",
                    "apiKey": None,
                },
                "rerank": {"enabled": False, "baseUrl": "", "model": "", "apiKey": ""},
                "privateMode": False,
            },
        )
        assert resp.status_code == 200
        assert app.state.llm.settings.chat_api_key == "chat-secret"
        assert app.state.llm.settings.embedding_api_key == "embed-secret"
        assert app.state.llm.embedding_index == "text-embedding-3-small"
        assert app.state.sqlite.list_pending_vector_bindings(limit=10) == []
        # 停用状态不允许连接测试
        disabled_test = client.post(
            PATH + "/test",
            json={"kind": "rerank", "enabled": False, "baseUrl": "", "model": ""},
        )
        assert disabled_test.status_code == 400


def test_private_mode_skips_external_pdf_parser(tmp_path):
    cfg = settings(
        tmp_path,
        external_parser_url="https://parser.example/parse",
        embedding_base_url="",
        embedding_model="",
        chat_base_url="",
        chat_model="",
    )
    app = create_app(cfg)
    raw = b"%PDF-1.4\nnot-a-real-pdf"
    file_hash = hashlib.sha256(raw).hexdigest()
    external_calls = []

    async def fake_binding_state(kb_id, file_id):
        return {"active": True, "fileHash": file_hash}

    async def fake_download(file_id):
        return raw

    async def fake_report(*args, **kwargs):
        return None

    app.state.filehub.get_binding_state = fake_binding_state
    app.state.filehub.download_file = fake_download
    app.state.filehub.report_status = fake_report
    app.state.ingest._http_client = httpx.AsyncClient(
        transport=httpx.MockTransport(lambda req: external_calls.append(str(req.url)) or httpx.Response(500))
    )

    with TestClient(app, headers=HEADERS) as client:
        off = {"enabled": False, "baseUrl": "", "model": ""}
        assert client.put(PATH, json={**off, "embedding": off, "rerank": off, "privateMode": True}).status_code == 200
        ev_resp = client.post(
            "/internal/events?sync=true",
            json={
                "events": [
                    {
                        "id": 1,
                        "eventType": "BINDING_UPSERT",
                        "kbId": "kb-1",
                        "fileId": "file-1",
                        "fileHash": file_hash,
                        "payload": {"fileName": "secret.pdf", "relativePath": "secret.pdf"},
                    }
                ]
            },
        )
        assert ev_resp.status_code == 200
        assert external_calls == []
