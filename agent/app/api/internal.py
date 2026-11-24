"""内部接口：依赖健康检查与 RAG 同步桩（M4-01；RAG 在 M5 实现）。"""

from __future__ import annotations

import httpx
from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse

router = APIRouter(prefix="/internal", tags=["internal"])


@router.get("/health")
async def internal_health(request: Request) -> dict:
    settings = request.app.state.settings
    java_status = "unknown"
    try:
        async with httpx.AsyncClient(timeout=0.8, trust_env=False) as client:
            response = await client.get(f"{settings.java_base_url}/actuator/health")
            java_status = "up" if response.status_code == 200 else f"http_{response.status_code}"
    except httpx.HTTPError:
        java_status = "down"
    qdrant_status = "disabled"
    try:
        async with httpx.AsyncClient(timeout=0.8, trust_env=False) as client:
            response = await client.get(f"{settings.qdrant_url}/collections")
            qdrant_status = "up" if response.status_code == 200 else f"http_{response.status_code}"
    except httpx.HTTPError:
        qdrant_status = "down"
    return {
        "status": "ok" if java_status == "up" else "degraded",
        "java": java_status,
        "qdrant": qdrant_status,
        "llmMode": settings.llm_mode,
    }


@router.post("/rag/sync")
async def rag_sync() -> JSONResponse:
    return JSONResponse(
        status_code=501,
        content={"code": "NOT_IMPLEMENTED", "message": "RAG 增量索引在 M5 接入"},
    )


@router.post("/rag/rebuild")
async def rag_rebuild() -> JSONResponse:
    return JSONResponse(
        status_code=501,
        content={"code": "NOT_IMPLEMENTED", "message": "RAG 全量重建在 M5 接入"},
    )
