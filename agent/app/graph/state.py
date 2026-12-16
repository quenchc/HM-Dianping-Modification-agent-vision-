"""LangGraph 状态定义（M4-07）。

状态必须可被 MemorySaver 序列化，因此这里只放 dict/list/str/int，
Pydantic 模型在节点边界转换成 dict。
"""

from __future__ import annotations

from typing import Annotated, Any, TypedDict

from langchain_core.messages import AnyMessage
from langgraph.graph.message import add_messages


class AgentState(TypedDict, total=False):
    messages: Annotated[list[AnyMessage], add_messages]
    summary: str
    profile: dict[str, Any]
    intent: dict[str, Any]
    slots: dict[str, Any]
    plan: list[dict[str, Any]]
    tool_results: list[dict[str, Any]]
    retrieved_docs: list[dict[str, Any]]
    retrieved_context: str
    citations: list[dict[str, Any]]
    pending_action: dict[str, Any] | None
    write_approved: bool | None
    confirmed_at: str | None
    step_count: int
    tool_call_count: int
    llm_call_count: int
    token_usage: dict[str, int]
    errors: list[str]
    trace_id: str
    user_id: int
    session_id: str
    grade_retry: int
    need_replan: bool
    budget_exceeded: bool


def initial_state(
    message: str,
    user_id: int,
    session_id: str,
    trace_id: str,
) -> AgentState:
    from langchain_core.messages import HumanMessage

    return AgentState(
        messages=[HumanMessage(content=message)],
        summary="",
        profile={},
        intent={},
        slots={},
        plan=[],
        tool_results=[],
        retrieved_docs=[],
        retrieved_context="",
        citations=[],
        pending_action=None,
        write_approved=None,
        confirmed_at=None,
        step_count=0,
        tool_call_count=0,
        llm_call_count=0,
        token_usage={"input": 0, "output": 0},
        errors=[],
        trace_id=trace_id,
        user_id=user_id,
        session_id=session_id,
        grade_retry=0,
        need_replan=False,
        budget_exceeded=False,
    )
