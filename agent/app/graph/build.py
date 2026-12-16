"""StateGraph 组装与编译（M4-07）。"""

from __future__ import annotations

from langgraph.checkpoint.memory import MemorySaver
from langgraph.graph import END, StateGraph

from .nodes import AgentNodes, route_after_grade, route_after_guard, route_after_intent
from .state import AgentState


def build_graph(nodes: AgentNodes):
    builder = StateGraph(AgentState)
    builder.add_node("guard_input", nodes.guard_input)
    builder.add_node("load_context", nodes.load_context)
    builder.add_node("route_intent", nodes.route_intent)
    builder.add_node("answer_direct", nodes.answer_direct)
    builder.add_node("retrieve_knowledge", nodes.retrieve_knowledge)
    builder.add_node("plan_tools", nodes.plan)
    builder.add_node("execute_tools", nodes.execute_tools)
    builder.add_node("grade", nodes.grade)
    builder.add_node("compose", nodes.compose)

    builder.set_entry_point("guard_input")
    builder.add_conditional_edges(
        "guard_input",
        route_after_guard,
        {"route_intent": "route_intent", "load_context": "load_context"},
    )
    builder.add_edge("load_context", "route_intent")
    builder.add_conditional_edges(
        "route_intent",
        route_after_intent,
        {
            "answer_direct": "answer_direct",
            "retrieve_knowledge": "retrieve_knowledge",
            "plan_tools": "plan_tools",
        },
    )
    builder.add_edge("retrieve_knowledge", "compose")
    builder.add_edge("plan_tools", "execute_tools")
    builder.add_edge("execute_tools", "grade")
    builder.add_conditional_edges(
        "grade",
        route_after_grade,
        {"plan_tools": "plan_tools", "compose": "compose"},
    )
    builder.add_edge("answer_direct", END)
    builder.add_edge("compose", END)

    return builder.compile(checkpointer=MemorySaver())
