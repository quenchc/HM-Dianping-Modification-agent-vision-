"""FastAPI 入口。

M0 只提供 /health 与 traceId 基线；对话、RAG、工具在 M4–M6 接入。
"""

from __future__ import annotations

from contextlib import asynccontextmanager

import structlog
from fastapi import FastAPI

from .config import get_settings
from .observability.logging import TraceIdMiddleware, configure_logging

logger = structlog.get_logger(__name__)


def create_app() -> FastAPI:
    settings = get_settings()
    configure_logging(settings.log_level)

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        logger.info(
            "agent_started",
            service=settings.app_name,
            env=settings.env,
            llm_mode=settings.llm_mode,
            checkpoint=settings.checkpoint_backend,
        )
        yield

    app = FastAPI(
        title="城觅 Agent",
        version="0.1.0",
        docs_url=None if settings.env == "prod" else "/docs",
        redoc_url=None,
        lifespan=lifespan,
    )
    app.add_middleware(TraceIdMiddleware)

    @app.get("/health")
    def health() -> dict:
        return {
            "status": "ok",
            "service": settings.app_name,
            "env": settings.env,
            "llmMode": settings.llm_mode,
            "checkpoint": settings.checkpoint_backend,
        }

    return app


app = create_app()
