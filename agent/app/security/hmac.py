"""Java → Python 内网 HMAC 校验（M4-02）。

与 Java `InternalHmacSigner` 保持同一算法：
    payload   = METHOD \\n PATH \\n timestamp \\n nonce \\n sha256Hex(body)
    signature = hex(HMAC-SHA256(AGENT_INTERNAL_TOKEN, payload))
"""

from __future__ import annotations

import hashlib
import hmac
import threading
import time


class HmacError(Exception):
    def __init__(self, code: str, message: str, http_status: int = 401) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.http_status = http_status


class HmacVerifier:
    def __init__(self, secret: str, max_skew_seconds: int = 300, nonce_ttl_seconds: int = 600) -> None:
        self._secret = secret.strip()
        self._max_skew = max_skew_seconds
        self._nonce_ttl = nonce_ttl_seconds
        self._seen: dict[str, float] = {}
        self._lock = threading.Lock()

    def verify(self, method: str, path: str, body: bytes, headers: dict[str, str]) -> None:
        if not self._secret:
            raise HmacError(
                "INTERNAL_AUTH_NOT_CONFIGURED",
                "AGENT_INTERNAL_TOKEN 未配置，Python 拒绝所有内网调用",
                http_status=503,
            )
        timestamp_raw = headers.get("x-internal-timestamp", "")
        nonce = headers.get("x-internal-nonce", "")
        signature = headers.get("x-internal-signature", "")
        if not timestamp_raw or not nonce or not signature:
            raise HmacError("INVALID_ARGUMENT", "缺少内网签名头")

        try:
            timestamp = int(timestamp_raw)
        except ValueError as exc:
            raise HmacError("INVALID_ARGUMENT", "X-Internal-Timestamp 不是整数") from exc
        if abs(time.time() - timestamp) > self._max_skew:
            raise HmacError("UNAUTHORIZED", "内网签名时间戳超出允许窗口")
        if not (8 <= len(nonce) <= 128):
            raise HmacError("INVALID_ARGUMENT", "X-Internal-Nonce 长度非法")

        expected = sign(self._secret, method, path, timestamp, nonce, body)
        if not hmac.compare_digest(expected, signature.lower()):
            raise HmacError("UNAUTHORIZED", "内网签名不匹配")

        if self._is_replayed(nonce):
            raise HmacError("UNAUTHORIZED", "内网请求 nonce 重放")

    def _is_replayed(self, nonce: str) -> bool:
        now = time.time()
        with self._lock:
            if len(self._seen) > 1000:
                self._seen = {key: ts for key, ts in self._seen.items() if now - ts < self._nonce_ttl}
            if nonce in self._seen and now - self._seen[nonce] < self._nonce_ttl:
                return True
            self._seen[nonce] = now
            return False


def sign(secret: str, method: str, path: str, timestamp: int, nonce: str, body: bytes) -> str:
    body_hash = hashlib.sha256(body or b"").hexdigest()
    payload = f"{method.upper()}\n{path}\n{timestamp}\n{nonce}\n{body_hash}"
    return hmac.new(secret.encode("utf-8"), payload.encode("utf-8"), hashlib.sha256).hexdigest()
