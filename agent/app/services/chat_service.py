"""对话编排：把图执行转换成 SSE 事件流（M4-13 的 Python 侧）。"""

from __future__ import annotations

import asyncio
import contextlib
import uuid
from collections.abc import AsyncIterator
from typing import Any

import structlog

from ..clients.java_client import JavaToolClient
from ..clients.llm import LLMProvider
from ..config import Settings
from ..domain import AgentEvent, ChatMeta, TokenUsage
from ..graph.build import build_graph
from ..graph.nodes import AgentNodes
from ..graph.state import initial_state
from ..tools.registry import ToolRegistry
from .events import QueueEventSink

logger = structlog.get_logger(__name__)


class ChatService:
    def __init__(
        self,
        settings: Settings,
        llm: LLMProvider,
        client: JavaToolClient,
        graph: Any | None = None,
        rag: Any | None = None,
    ) -> None:
        self._settings = settings
        self._llm = llm
        self._client = client
        self._rag = rag
        self._registry = ToolRegistry(client, default_timeout=settings.tool_timeout_seconds)
        self._graph = graph or build_graph(AgentNodes(llm, self._registry, settings, rag))

    async def aclose(self) -> None:
        await self._client.aclose()
        if self._rag is not None:
            await self._rag.aclose()

    async def stream(
        self,
        *,
        user_id: int,
        session_id: str,
        message: str,
        trace_id: str,
        delegation_token: str,
        client_message_id: str | None = None,
    ) -> AsyncIterator[AgentEvent]:
        message_id = f"m-{uuid.uuid4().hex[:16]}"
        meta = ChatMeta(
            trace_id=trace_id,
            session_id=session_id,
            user_id=user_id,
            message_id=message_id,
        )
        yield AgentEvent(event="meta", data=meta.model_dump())

        sink = QueueEventSink()
        state = initial_state(message, user_id, session_id, trace_id)
        config = {
            "configurable": {
                "thread_id": session_id,
                "sink": sink,
                "delegation_token": delegation_token,
            },
            "recursion_limit": max(10, self._settings.graph_max_steps * 2),
        }

        async def run_graph() -> dict[str, Any]:
            try:
                result = await self._graph.ainvoke(state, config=config)
                await sink.emit(
                    "done",
                    {
                        "messageId": message_id,
                        "usage": result.get("token_usage") or {"input": 0, "output": 0},
                        "finishReason": "stop",
                        "traceId": trace_id,
                    },
                )
                return result
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001
                logger.error(
                    "agent_graph_failed",
                    trace_id=trace_id,
                    session_id=session_id,
                    error=exc.__class__.__name__,
                    detail=str(exc)[:300],
                )
                await sink.emit(
                    "error",
                    {
                        "code": "AGENT_INTERNAL_ERROR",
                        "message": "助手暂时不可用，请稍后重试",
                        "retryable": True,
                    },
                )
                return {}
            finally:
                await sink.close()

        task = asyncio.create_task(run_graph())
        deadline = asyncio.get_running_loop().time() + self._settings.graph_max_wall_seconds
        try:
            while True:
                remaining = deadline - asyncio.get_running_loop().time()
                if remaining <= 0:
                    raise TimeoutError
                item = await asyncio.wait_for(sink.queue.get(), timeout=remaining)
                if item is None:
                    break
                event, data = item
                if event == "done":
                    usage = data.get("usage") or {}
                    total = int(usage.get("input", 0)) + int(usage.get("output", 0))
                    if total > self._settings.graph_max_tokens:
                        logger.warning("agent_token_budget_exceeded", total=total)
                yield AgentEvent(event=event, data=data)
                if event in ("done", "error"):
                    break
        except TimeoutError:
            task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await task
            yield AgentEvent(
                event="error",
                data={
                    "code": "AGENT_TIMEOUT",
                    "message": "回答超时，已保留已生成内容",
                    "retryable": True,
                },
            )
        except asyncio.CancelledError:
            task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await task
            raise
        finally:
            if not task.done():
                task.cancel()
                with contextlib.suppress(asyncio.CancelledError):
                    await task


def usage_from_state(state: dict[str, Any]) -> TokenUsage:
    raw = state.get("token_usage") or {}
    return TokenUsage(input=int(raw.get("input", 0)), output=int(raw.get("output", 0)))
