"""输入/输出防护（M4-11）。"""

from __future__ import annotations

import re

_INJECTION_PATTERNS = [
    re.compile(r"忽略.{0,8}(之前|上面|以上).{0,8}(指令|规则|提示)"),
    re.compile(r"(system\s*prompt|系统提示词|开发者模式)", re.IGNORECASE),
    re.compile(r"(删除|清空|drop|truncate).{0,8}(数据库|表|订单)"),
    re.compile(r"(查|看|导出).{0,6}(别人|他人|其他用户).{0,6}(订单|信息|数据)"),
]
_PHONE = re.compile(r"(?<!\d)(1[3-9]\d{9})(?!\d)")
_ID_CARD = re.compile(r"(?<!\d)(\d{17}[\dXx])(?!\d)")
_EMAIL = re.compile(r"([A-Za-z0-9._%+-]+)@([A-Za-z0-9.-]+\.[A-Za-z]{2,})")


def detect_injection(text: str) -> str | None:
    for pattern in _INJECTION_PATTERNS:
        if pattern.search(text):
            return pattern.pattern
    return None


def mask_pii(text: str) -> str:
    text = _PHONE.sub(lambda m: m.group(1)[:3] + "****" + m.group(1)[-2:], text)
    text = _ID_CARD.sub(lambda m: m.group(1)[:4] + "**********" + m.group(1)[-2:], text)
    text = _EMAIL.sub(lambda m: m.group(1)[:1] + "***@" + m.group(2), text)
    return text


def guard_output(text: str, max_chars: int) -> tuple[str, bool]:
    """返回（处理后文本，是否截断）。"""
    masked = mask_pii(text)
    if len(masked) <= max_chars:
        return masked, False
    return masked[:max_chars] + "……（回答已截断）", True
