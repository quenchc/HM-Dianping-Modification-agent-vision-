from __future__ import annotations

import json
import time

from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app
from app.security.hmac import sign

SECRET = "rag-api-secret"


class FakeChatService:
    async def stream(self, **kwargs):
        if False:  # pragma: no cover
            yield None

    async def aclose(self):
        return None


class FakeRag:
    def __init__(self) -> None:
        self.synced: list[dict] = []
        self.rebuilt = 0

    async def sync(self, doc_type, source_id, op, token, *, trace_id=""):
        self.synced.append(
            {"docType": doc_type, "sourceId": source_id, "op": op, "token": token}
        )
        return {"op": "upsert", "docType": doc_type, "sourceId": source_id, "chunks": 1}

    async def rebuild(self, token, *, trace_id=""):
        self.rebuilt += 1
        return {"documents": 2, "chunks": 3, "collection": "next"}

    async def stats(self):
        return {"points": 3, "embedding": {"mode": "mock"}}


def headers(path: str, body: bytes, nonce: str = "rag-nonce-1") -> dict[str, str]:
    timestamp = int(time.time())
    return {
        "X-Internal-Timestamp": str(timestamp),
        "X-Internal-Nonce": nonce,
        "X-Internal-Signature": sign(SECRET, "POST", path, timestamp, nonce, body),
        "Content-Type": "application/json",
    }


def make_client():
    settings = Settings(llm_mode="mock", agent_internal_token=SECRET, rag_enabled=True)
    app = create_app(settings=settings, chat_service=FakeChatService())
    rag = FakeRag()
    app.state.rag_service = rag
    return TestClient(app), rag, settings


def test_sync_requires_hmac():
    client, rag, _ = make_client()
    body = json.dumps({"docType": "shop", "sourceId": 12, "op": "UPSERT"}).encode()
    with client:
        response = client.post(
            "/internal/rag/sync", content=body, headers={"Content-Type": "application/json"}
        )
    assert response.status_code == 401
    assert rag.synced == []


def test_sync_indexes_with_service_token():
    client, rag, _ = make_client()
    body = json.dumps(
        {"docType": "shop", "sourceId": 12, "op": "UPSERT", "delegationToken": "svc-token"}
    ).encode()
    with client:
        response = client.post(
            "/internal/rag/sync", content=body, headers=headers("/internal/rag/sync", body)
        )
    assert response.status_code == 200
    assert response.json()["op"] == "upsert"
    assert rag.synced == [
        {"docType": "shop", "sourceId": 12, "op": "UPSERT", "token": "svc-token"}
    ]


def test_rebuild_requires_token():
    client, _, _ = make_client()
    body = json.dumps({}).encode()
    with client:
        response = client.post(
            "/internal/rag/rebuild", content=body, headers=headers("/internal/rag/rebuild", body)
        )
    assert response.status_code == 400


def test_rebuild_returns_counts():
    client, rag, _ = make_client()
    body = json.dumps({"delegationToken": "svc-token"}).encode()
    with client:
        response = client.post(
            "/internal/rag/rebuild", content=body, headers=headers("/internal/rag/rebuild", body)
        )
    assert response.status_code == 200
    assert response.json()["documents"] == 2
    assert rag.rebuilt == 1


def test_stats_is_read_only():
    client, _, _ = make_client()
    with client:
        response = client.get("/internal/rag/stats")
    assert response.status_code == 200
    assert response.json()["data"]["points"] == 3
