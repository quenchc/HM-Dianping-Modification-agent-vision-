"""LangGraph 节点：防护、上下文、路由、规划、执行、反思、生成（M4-07..M4-12）。"""

from __future__ import annotations

import asyncio
import json
import re
from typing import TYPE_CHECKING, Any

from langchain_core.messages import AIMessage
from langchain_core.runnables import RunnableConfig

from ..clients.java_client import ToolContext
from ..clients.llm import LLMProvider, rule_plan, rule_route
from ..config import Settings
from ..domain import Intent, IntentResult, PlanResult, Slots, TokenUsage, ToolResult
from ..tools.registry import ToolRegistry
from .guards import detect_injection, guard_output, mask_pii
from .prompts import (
    CHITCHAT_REPLY,
    KNOWLEDGE_EMPTY_REPLY,
    ORDER_PENDING_REPLY,
    OUT_OF_SCOPE_REPLY,
)
from .state import AgentState

if TYPE_CHECKING:
    from ..rag.service import RagService

_DISPLAY_NAMES = {
    "search_shops": "正在搜索附近店铺",
    "get_shop_detail": "正在查询店铺详情",
    "list_vouchers": "正在查询优惠券",
}
_DIRECT_INTENTS = {Intent.OUT_OF_SCOPE, Intent.CHITCHAT, Intent.ORDER}
_SENTENCE = re.compile(r"(?<=[。！？])")


class AgentNodes:
    def __init__(
        self,
        llm: LLMProvider,
        registry: ToolRegistry,
        settings: Settings,
        rag: RagService | None = None,
    ) -> None:
        self._llm = llm
        self._registry = registry
        self._settings = settings
        self._rag = rag

    async def guard_input(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        text = _last_user_text(state)
        errors = list(state.get("errors") or [])
        blocked = None
        if len(text) > self._settings.chat_max_chars:
            blocked = f"输入超过 {self._settings.chat_max_chars} 字"
        else:
            injection = detect_injection(text)
            if injection:
                blocked = "输入包含疑似提示注入"
                errors.append(f"guard_input: injection={injection}")
        updates: dict[str, Any] = {}
        if blocked:
            intent = IntentResult(intent=Intent.OUT_OF_SCOPE, slots=Slots(), confidence=1.0, reason=blocked)
            updates.update({"intent": intent.model_dump(mode="json"), "slots": {}, "errors": errors})
        elif errors:
            updates["errors"] = errors
        return updates

    async def load_context(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        ctx = _tool_context(state, config)
        profile = {}
        result = await self._registry.load_profile(ctx, limit=8)
        if result.ok and isinstance(result.data, dict):
            profile = {
                "tags": result.data.get("tags") or [],
                "userId": result.data.get("userId"),
            }
        return {"profile": profile}

    async def route_intent(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        existing = state.get("intent") or {}
        if existing:
            # guard_input 已判定越界，不再消耗模型调用
            return {}

        text = _last_user_text(state)
        profile = state.get("profile") or {}
        usage = TokenUsage()
        errors = list(state.get("errors") or [])
        llm_calls = _int(state, "llm_call_count")

        # 规则快路径：高频意图直接命中，避免两次 LLM 往返把首字拖到 4-6 秒。
        fast = rule_route(text)
        if self._settings.fast_path_enabled and _rule_confident(fast):
            return {
                "intent": fast.model_dump(mode="json"),
                "slots": fast.slots.model_dump(mode="json"),
                "llm_call_count": llm_calls,
                "token_usage": _add_usage(state, usage),
                "errors": errors,
            }

        try:
            if llm_calls >= self._settings.graph_max_llm_calls:
                raise RuntimeError("LLM 调用预算已用尽")
            result = await asyncio.wait_for(self._llm.route(text, profile, usage), timeout=3.0)
            llm_calls += 1
        except Exception as exc:  # noqa: BLE001 - 模型失败必须降级而不是中断
            result = rule_route(text)
            errors.append(f"route_intent fallback: {exc.__class__.__name__}")
        return {
            "intent": result.model_dump(mode="json"),
            "slots": result.slots.model_dump(mode="json"),
            "llm_call_count": llm_calls,
            "token_usage": _add_usage(state, usage),
            "errors": errors,
        }

    async def answer_direct(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        intent = _intent(state).intent
        if intent == Intent.CHITCHAT:
            text = CHITCHAT_REPLY
        elif intent == Intent.ORDER:
            text = ORDER_PENDING_REPLY
        else:
            text = OUT_OF_SCOPE_REPLY
        await _stream_text(config, text)
        return {
            "messages": [AIMessage(content=text)],
        }

    async def retrieve_knowledge(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        """KNOWLEDGE 意图：检索 → 重排 → 引用；检索失败降级为空结果而不是报错。"""
        text = _last_user_text(state)
        slots = state.get("slots") or {}
        errors = list(state.get("errors") or [])
        docs: list[dict[str, Any]] = []
        context = ""
        sources: list[dict[str, Any]] = []
        if self._rag is None or not self._settings.rag_enabled:
            errors.append("retrieve_knowledge: rag disabled")
        else:
            try:
                docs, context, sources = await asyncio.wait_for(
                    self._rag.retrieve_for_chat(text, slots),
                    timeout=2.5,
                )
            except Exception as exc:  # noqa: BLE001 - 检索失败不能影响回答链路
                errors.append(f"retrieve_knowledge fallback: {exc.__class__.__name__}")
        if sources:
            await _emit(config, "sources", {"items": sources})
        return {
            "retrieved_docs": docs,
            "retrieved_context": context,
            "citations": sources,
            "step_count": _int(state, "step_count") + 1,
            "errors": errors,
        }

    async def plan(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        errors = list(state.get("errors") or [])
        if (
            _int(state, "step_count") >= self._settings.graph_max_steps
            or _int(state, "llm_call_count") >= self._settings.graph_max_llm_calls
            or _int(state, "tool_call_count") >= self._settings.graph_max_tool_calls
        ):
            errors.append("plan: budget exhausted")
            return {
                "plan": [],
                "budget_exceeded": True,
                "errors": errors,
            }

        text = _last_user_text(state)
        intent = _intent(state)
        retry = _int(state, "grade_retry") > 0
        usage = TokenUsage()
        plan: PlanResult | None = None

        # 规则快路径：明确的推荐/搜索/详情/券直接生成计划，LLM 只处理规则无法覆盖的长尾。
        if self._settings.fast_path_enabled and not retry:
            fast_plan = rule_plan(text, intent, retry=False)
            fast_calls: list[dict[str, Any]] = []
            for call in fast_plan.calls:
                model, _ = self._registry.validate(call.name, call.arguments)
                if model is not None:
                    fast_calls.append({"name": call.name, "arguments": model.model_dump(mode="json")})
            if fast_calls:
                return {
                    "plan": fast_calls,
                    "need_replan": False,
                    "step_count": _int(state, "step_count") + 1,
                    "errors": errors,
                }

        # 重试是机械放宽条件，不再消耗一次 LLM：真实模型下这一步会把 20s 预算吃光。
        if retry:
            fallback = rule_plan(text, intent, retry=True)
            calls: list[dict[str, Any]] = []
            for call in fallback.calls:
                model, _ = self._registry.validate(call.name, call.arguments)
                if model is not None:
                    calls.append({"name": call.name, "arguments": model.model_dump(mode="json")})
            return {
                "plan": calls,
                "need_replan": False,
                "step_count": _int(state, "step_count") + 1,
                "errors": errors,
            }

        try:
            plan = await asyncio.wait_for(
                self._llm.plan(text, intent, self._registry.schemas(), usage, retry=retry),
                timeout=4.0,
            )
        except Exception as exc:  # noqa: BLE001
            errors.append(f"plan fallback: {exc.__class__.__name__}")

        calls: list[dict[str, Any]] = []
        if plan is not None:
            for call in plan.calls[:3]:
                model, error = self._registry.validate(call.name, call.arguments)
                if model is None:
                    errors.append(f"plan invalid: {error}")
                    continue
                calls.append({"name": call.name, "arguments": model.model_dump(mode="json")})
        if not calls:
            fallback = rule_plan(text, intent, retry=retry)
            for call in fallback.calls:
                model, _ = self._registry.validate(call.name, call.arguments)
                if model is not None:
                    calls.append({"name": call.name, "arguments": model.model_dump(mode="json")})
        return {
            "plan": calls,
            "need_replan": False,
            "llm_call_count": _int(state, "llm_call_count") + (1 if plan is not None else 0),
            "token_usage": _add_usage(state, usage),
            "errors": errors,
        }

    async def execute_tools(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        calls = list(state.get("plan") or [])
        remaining = self._settings.graph_max_tool_calls - _int(state, "tool_call_count")
        errors = list(state.get("errors") or [])
        if remaining <= 0:
            return {
                "tool_results": [],
                "budget_exceeded": True,
                "errors": errors + ["execute_tools: tool budget exhausted"],
            }
        calls = calls[:remaining]
        ctx = _tool_context(state, config)
        sink = _sink(config)

        async def run_one(call: dict[str, Any]) -> ToolResult:
            name = call["name"]
            arguments = call.get("arguments") or {}
            if sink:
                await sink.emit(
                    "tool_start",
                    {
                        "tool": name,
                        "displayName": _DISPLAY_NAMES.get(name, name),
                        "argsSummary": _summarize(args=arguments),
                    },
                )
            result = await self._registry.execute(name, arguments, ctx)
            if sink:
                await sink.emit(
                    "tool_end",
                    {
                        "tool": name,
                        "ok": result.ok,
                        "latencyMs": result.latency_ms,
                        "errorCode": None if result.ok else result.code,
                    },
                )
            return result

        results = await asyncio.gather(*(run_one(call) for call in calls))
        for result in results:
            if not result.ok:
                errors.append(f"{result.tool}: {result.code}")
        return {
            "tool_results": [result.model_dump(mode="json") for result in results],
            "tool_call_count": _int(state, "tool_call_count") + len(calls),
            "step_count": _int(state, "step_count") + 1,
            "errors": errors,
        }

    async def grade(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        results = state.get("tool_results") or []
        sufficient = any(_has_data(result) for result in results)
        retry = _int(state, "grade_retry")
        budget_ok = (
            retry < 2
            and _int(state, "step_count") < self._settings.graph_max_steps
            and _int(state, "tool_call_count") < self._settings.graph_max_tool_calls
        )
        updates: dict[str, Any] = {}
        if sufficient or not budget_ok or not results:
            updates["plan"] = []
            updates["need_replan"] = False
            return updates
        updates["grade_retry"] = retry + 1
        updates["plan"] = []
        updates["need_replan"] = True
        return updates

    async def compose(self, state: AgentState, config: RunnableConfig) -> dict[str, Any]:
        text = _last_user_text(state)
        profile = state.get("profile") or {}
        results = state.get("tool_results") or []
        docs = state.get("retrieved_docs") or []
        knowledge = state.get("retrieved_context") or ""
        usage = TokenUsage()
        errors = list(state.get("errors") or [])
        total_tokens = sum((state.get("token_usage") or {}).values())
        usage_ok = (
            _int(state, "llm_call_count") < self._settings.graph_max_llm_calls
            and total_tokens < self._settings.graph_max_tokens
        )

        if _intent(state).intent == Intent.KNOWLEDGE and not docs:
            await _stream_text(config, KNOWLEDGE_EMPTY_REPLY)
            return {
                "messages": [AIMessage(content=KNOWLEDGE_EMPTY_REPLY)],
                "errors": errors,
            }

        # 先发一个由工具结果/检索结果 grounding 的短开场，用户立刻看到内容；
        # LLM 只补充细节，避免首字被模型首 token 延迟拖到 2-6 秒。
        prefix = _knowledge_prefix(docs) or _grounded_prefix(results)
        answer = ""
        if prefix:
            answer = prefix
            await _emit(config, "delta", {"text": prefix})

        generated = ""
        truncated = False
        if usage_ok:
            try:
                async for chunk in self._llm.compose_stream(
                    text, profile, results, prefix, knowledge
                ):
                    safe_chunk = mask_pii(chunk)
                    if len(answer) + len(safe_chunk) > self._settings.output_max_chars:
                        remaining = self._settings.output_max_chars - len(answer)
                        if remaining > 0:
                            safe_chunk = safe_chunk[:remaining]
                        truncated = True
                    if safe_chunk:
                        generated += safe_chunk
                        answer += safe_chunk
                        await _emit(config, "delta", {"text": safe_chunk})
                    if truncated:
                        break
            except Exception as exc:  # noqa: BLE001
                errors.append(f"compose fallback: {exc.__class__.__name__}")
        if not generated:
            generated = _fallback_answer(results, profile, prefix=prefix, docs=docs)
            await _stream_text(config, generated)
            answer += generated
        answer, _ = guard_output(answer, self._settings.output_max_chars)
        usage.input += max(1, len(json.dumps(results, ensure_ascii=False)) // 4)
        usage.output += max(1, len(answer) // 4)
        return {
            "messages": [AIMessage(content=answer)],
            "llm_call_count": _int(state, "llm_call_count") + (1 if usage_ok else 0),
            "token_usage": _add_usage(state, usage),
            "errors": errors,
        }


def route_after_guard(state: AgentState) -> str:
    return "route_intent" if state.get("intent") else "load_context"


def route_after_intent(state: AgentState) -> str:
    intent = _intent(state).intent
    if intent == Intent.KNOWLEDGE:
        return "retrieve_knowledge"
    return "answer_direct" if intent in _DIRECT_INTENTS else "plan_tools"


def route_after_grade(state: AgentState) -> str:
    if state.get("need_replan") and not state.get("budget_exceeded"):
        return "plan_tools"
    return "compose"


def _intent(state: AgentState) -> IntentResult:
    raw = state.get("intent") or {}
    if not raw:
        return IntentResult(intent=Intent.SEARCH)
    return IntentResult.model_validate(raw)


def _rule_confident(result: IntentResult) -> bool:
    """规则命中了明确意图时直接使用；纯 SEARCH 且无任何槽位时交给 LLM。"""
    if result.intent != Intent.SEARCH:
        return True
    slots = result.slots
    return any(
        value is not None
        for value in (slots.keyword, slots.type_id, slots.max_avg_price, slots.shop_id, slots.voucher_id)
    )


def _int(state: AgentState, key: str) -> int:
    value = state.get(key, 0)  # type: ignore[arg-type]
    return int(value or 0)


def _add_usage(state: AgentState, usage: TokenUsage) -> dict[str, int]:
    current = state.get("token_usage") or {}
    return {
        "input": int(current.get("input", 0)) + usage.input,
        "output": int(current.get("output", 0)) + usage.output,
    }


def _last_user_text(state: AgentState) -> str:
    for message in reversed(state.get("messages") or []):
        if getattr(message, "type", "") in ("human", "user"):
            content = message.content
            if isinstance(content, str):
                return content
            return json.dumps(content, ensure_ascii=False)
    return ""


def _tool_context(state: AgentState, config: RunnableConfig | None = None) -> ToolContext:
    token = ""
    if config:
        token = str((config.get("configurable") or {}).get("delegation_token") or "")
    return ToolContext(
        user_id=int(state.get("user_id") or 0),
        session_id=str(state.get("session_id") or ""),
        trace_id=str(state.get("trace_id") or ""),
        delegation_token=token,
    )


def _sink(config: RunnableConfig | None):
    if not config:
        return None
    return (config.get("configurable") or {}).get("sink")


async def _emit(config: RunnableConfig | None, event: str, data: dict[str, Any]) -> None:
    sink = _sink(config)
    if sink:
        await sink.emit(event, data)


async def _stream_text(config: RunnableConfig | None, text: str) -> None:
    for sentence in _SENTENCE.split(text):
        if sentence:
            await _emit(config, "delta", {"text": mask_pii(sentence)})


def _summarize(args: dict[str, Any]) -> str:
    text = json.dumps(args, ensure_ascii=False)
    return text[:120]


def _has_data(result: dict[str, Any]) -> bool:
    if not result.get("ok"):
        return False
    data = result.get("data")
    if isinstance(data, dict):
        items = data.get("items")
        if isinstance(items, list):
            return len(items) > 0
        return bool(data)
    return bool(data)


def _grounded_prefix(results: list[dict[str, Any]]) -> str:
    for result in results:
        if not result.get("ok"):
            continue
        data = result.get("data")
        if not isinstance(data, dict):
            continue
        if result.get("tool") == "search_shops" and data.get("items"):
            total = data.get("total") or len(data["items"])
            return f"我按当前条件找到 {total} 家店。"
        if result.get("tool") == "get_shop_detail":
            return f"{data.get('name') or '这家店'} 的信息如下。"
        if result.get("tool") == "list_vouchers" and data.get("items"):
            return f"查到 {len(data['items'])} 张券。"
    return "这次没查到明确结果。"


def _knowledge_prefix(docs: list[dict[str, Any]]) -> str:
    if not docs:
        return ""
    return "我从评价和探店内容里找到这些信息。"


def _fallback_answer(
    results: list[dict[str, Any]],
    profile: dict[str, Any],
    prefix: str = "",
    docs: list[dict[str, Any]] | None = None,
) -> str:
    if docs:
        payload = docs[0].get("payload") or {}
        text = " ".join(str(payload.get("text") or "").split())
        excerpt = text[:160] + ("…" if len(text) > 160 else "")
        title = payload.get("title") or "相关资料"
        lead = "其中提到：" if prefix else f"根据{title}："
        return f"{lead}{excerpt} [1]。"
    for result in results:
        if not result.get("ok"):
            continue
        data = result.get("data")
        if not isinstance(data, dict):
            continue
        if result.get("tool") == "search_shops" and data.get("items"):
            items = data["items"][:3]
            parts = []
            for item in items:
                name = item.get("name") or "未命名店铺"
                score = item.get("score")
                price = item.get("avgPrice")
                extras = [str(score)] if score is not None else []
                extras.append(f"人均 {price} 元" if price is not None else "")
                parts.append(name + ("（" + "，".join(filter(None, extras)) + "）" if extras else ""))
            if prefix:
                return "其中：" + "；".join(parts) + "。"
            return "找到这些符合条件的店：" + "；".join(parts) + "。"
        if result.get("tool") == "get_shop_detail":
            if prefix:
                return (
                    f"评分 {data.get('score', '未知')}，地址 {data.get('address', '未知')}，"
                    f"营业时间 {data.get('openHours', '未知')}。"
                )
            return (
                f"{data.get('name', '这家店')}，评分 {data.get('score', '未知')}，"
                f"地址 {data.get('address', '未知')}，营业时间 {data.get('openHours', '未知')}。"
            )
        if result.get("tool") == "list_vouchers" and data.get("items"):
            titles = "；".join(str(item.get("title") or "优惠券") for item in data["items"][:3])
            if prefix:
                return f"可用券：{titles}。"
            return f"可用券：{titles}。"
    if prefix:
        return "可以补充位置或放宽预算，我再找一次。"
    if profile.get("tags"):
        return "暂时没查到明确结果；可以补充位置或人均预算，我再按你的口味偏好找一次。"
    return "没查到符合条件的店。可以告诉我大概位置、想吃什么和人均预算。"
