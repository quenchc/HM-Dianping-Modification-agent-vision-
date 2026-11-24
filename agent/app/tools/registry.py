"""工具白名单、参数 Schema 与执行（M4-09/M4-12）。

模型只能看到白名单内的工具；参数先过 Pydantic，再交给 Java 客户端。
结果统一裁剪到 4KB，避免把整页数据塞进上下文。
"""

from __future__ import annotations

import asyncio
import json
from dataclasses import dataclass
from typing import Any

from pydantic import BaseModel, ConfigDict, Field, ValidationError

from ..clients.java_client import JavaToolClient, ToolContext
from ..domain import ToolResult


class SearchShopsArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")

    keyword: str | None = Field(default=None, max_length=50)
    type_id: int | None = Field(default=None, gt=0)
    x: float | None = Field(default=None, ge=-180, le=180)
    y: float | None = Field(default=None, ge=-90, le=90)
    max_avg_price: int | None = Field(default=None, ge=0)
    sort_by: str | None = Field(default=None, pattern="^(score|price)$")
    page: int = Field(default=1, ge=1, le=1000)


class GetShopDetailArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")

    shop_id: int = Field(gt=0)


class ListVouchersArgs(BaseModel):
    model_config = ConfigDict(extra="forbid")

    shop_id: int | None = Field(default=None, gt=0)
    voucher_id: int | None = Field(default=None, gt=0)
    limit: int = Field(default=5, ge=1, le=20)


@dataclass(frozen=True)
class ToolSpec:
    name: str
    description: str
    args_model: type[BaseModel]
    timeout_seconds: float = 1.5

    def schema_for_prompt(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "description": self.description,
            "parameters": self.args_model.model_json_schema(),
        }


TOOL_SPECS: dict[str, ToolSpec] = {
    "search_shops": ToolSpec(
        name="search_shops",
        description=(
            "按关键词、类型、人均预算筛选店铺，只返回店铺摘要（最多 5 条 + total）。"
            "需要营业时间、地址详情或券列表时不要用本工具，改用 get_shop_detail 或 list_vouchers。"
        ),
        args_model=SearchShopsArgs,
    ),
    "get_shop_detail": ToolSpec(
        name="get_shop_detail",
        description=(
            "按 shopId 查询店铺详情与最多 5 张券；用户只给店名而不知道 shopId 时，"
            "先用 search_shops 找到店铺。"
        ),
        args_model=GetShopDetailArgs,
    ),
    "list_vouchers": ToolSpec(
        name="list_vouchers",
        description="按 shopId 或 voucherId 查询可用券与库存；只查券、不领券。",
        args_model=ListVouchersArgs,
    ),
}


class ToolRegistry:
    def __init__(self, client: JavaToolClient, default_timeout: float = 1.5) -> None:
        self._client = client
        self._default_timeout = default_timeout

    @property
    def names(self) -> list[str]:
        return list(TOOL_SPECS.keys())

    def schemas(self) -> list[dict[str, Any]]:
        return [spec.schema_for_prompt() for spec in TOOL_SPECS.values()]

    def validate(self, name: str, arguments: dict[str, Any]) -> tuple[BaseModel | None, str | None]:
        spec = TOOL_SPECS.get(name)
        if spec is None:
            return None, f"未知工具：{name}"
        try:
            return spec.args_model.model_validate(arguments), None
        except ValidationError as exc:
            return None, f"{name} 参数不合法：{exc.errors()[0].get('msg', 'invalid')}"

    async def load_profile(self, ctx: ToolContext, limit: int = 8) -> ToolResult:
        """画像不是模型可调用的工具，只用于上下文加载。"""
        try:
            async with asyncio.timeout(self._default_timeout):
                return trim_payload(await self._client.get_profile(ctx, limit=limit))
        except TimeoutError:
            return ToolResult(
                tool="get_profile",
                ok=False,
                code="TOOL_TIMEOUT",
                message="画像读取超时",
                retryable=True,
            )

    async def execute(self, name: str, arguments: dict[str, Any], ctx: ToolContext) -> ToolResult:
        model, error = self.validate(name, arguments)
        if model is None:
            return ToolResult(
                tool=name,
                ok=False,
                code="INVALID_ARGUMENT",
                message=error or "参数不合法",
                retryable=False,
                arguments=arguments,
            )
        spec = TOOL_SPECS[name]
        timeout = spec.timeout_seconds or self._default_timeout
        try:
            async with asyncio.timeout(timeout):
                if name == "search_shops":
                    result = await self._client.search_shops(ctx, model.model_dump())
                elif name == "get_shop_detail":
                    result = await self._client.get_shop_detail(ctx, model.model_dump())
                elif name == "list_vouchers":
                    result = await self._client.list_vouchers(ctx, model.model_dump())
                else:  # pragma: no cover - 白名单已排除
                    raise ValueError(f"未实现的工具：{name}")
        except TimeoutError:
            return ToolResult(
                tool=name,
                ok=False,
                code="TOOL_TIMEOUT",
                message=f"{name} 超过 {timeout}s",
                retryable=True,
                arguments=arguments,
            )
        return trim_payload(result)


def trim_payload(result: ToolResult, max_bytes: int = 4096) -> ToolResult:
    """把工具结果裁剪到 4KB；优先保留前几条，明确标记 truncated。"""
    if result.data is None:
        return result
    serialized = json.dumps(result.data, ensure_ascii=False)
    if len(serialized.encode("utf-8")) <= max_bytes:
        return result

    data = result.data
    if isinstance(data, dict) and isinstance(data.get("items"), list):
        items = data["items"]
        while (
            items
            and len(json.dumps({**data, "items": items}, ensure_ascii=False).encode("utf-8")) > max_bytes
        ):
            items = items[:-1]
        data = {**data, "items": items, "truncated": True}
    else:
        text = serialized
        while len(text.encode("utf-8")) > max_bytes and len(text) > 0:
            text = text[: int(len(text) * 0.8)]
        data = text + "…"
    return result.model_copy(update={"data": data})
