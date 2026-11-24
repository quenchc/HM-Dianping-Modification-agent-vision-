"""测试用假 Java 客户端：实现 ToolRegistry/ChatService 用到的方法。"""

from __future__ import annotations

from typing import Any

from app.clients.java_client import ToolContext
from app.domain import ToolResult


class FakeJavaClient:
    def __init__(self) -> None:
        self.calls: list[tuple[str, dict[str, Any]]] = []
        self.search_results: list[ToolResult] = []
        self.detail_result: ToolResult | None = None
        self.voucher_result: ToolResult | None = None
        self.profile_result: ToolResult | None = None
        self.delay_seconds = 0.0

    async def get_profile(self, ctx: ToolContext, limit: int = 8) -> ToolResult:
        if self.profile_result is not None:
            return self.profile_result
        return ToolResult(
            tool="get_profile",
            ok=True,
            data={"userId": ctx.user_id, "tags": [{"tag": "火锅", "weight": 2.0}]},
        )

    async def search_shops(self, ctx: ToolContext, arguments: dict[str, Any]) -> ToolResult:
        import asyncio

        self.calls.append(("search_shops", arguments))
        if self.delay_seconds:
            await asyncio.sleep(self.delay_seconds)
        if self.search_results:
            return self.search_results.pop(0)
        return ToolResult(
            tool="search_shops",
            ok=True,
            data={
                "items": [{"shopId": 12, "name": "蜀香园", "score": 4.8, "avgPrice": 88}],
                "total": 1,
                "truncated": False,
            },
        )

    async def get_shop_detail(self, ctx: ToolContext, arguments: dict[str, Any]) -> ToolResult:
        self.calls.append(("get_shop_detail", arguments))
        if self.detail_result is not None:
            return self.detail_result
        return ToolResult(
            tool="get_shop_detail",
            ok=True,
            data={
                "shopId": 12,
                "name": "蜀香园",
                "score": 4.8,
                "address": "某路 1 号",
                "openHours": "10:00-22:00",
                "vouchers": [],
            },
        )

    async def list_vouchers(self, ctx: ToolContext, arguments: dict[str, Any]) -> ToolResult:
        self.calls.append(("list_vouchers", arguments))
        if self.voucher_result is not None:
            return self.voucher_result
        return ToolResult(
            tool="list_vouchers",
            ok=True,
            data={"items": [{"title": "满 100 减 30"}], "total": 1, "truncated": False},
        )

    async def aclose(self) -> None:
        return None
