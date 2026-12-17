"""Read-only client for the bank API (payment-service, through the gateway).

Every call carries the end user's own JWT. The assistant has no credentials of
its own, so it can never read more than the person asking could read in the
dashboard: a USER asking about someone else's payment gets the bank's 404.
"""
from __future__ import annotations

import httpx


class BankError(Exception):
    def __init__(self, status: int, code: str):
        super().__init__(f"bank returned {status} ({code})")
        self.status = status
        self.code = code


class Bank:
    def __init__(self, base_url: str, timeout_s: float = 10.0, transport: httpx.BaseTransport | None = None):
        self.http = httpx.Client(base_url=base_url.rstrip("/"),
                                 timeout=httpx.Timeout(timeout_s, connect=2.0), transport=transport)

    def _get(self, path: str, token: str, request_id: str | None = None):
        headers = {"Authorization": f"Bearer {token}", "Accept": "application/json"}
        if request_id:
            headers["X-Request-ID"] = request_id
        try:
            resp = self.http.get(path, headers=headers)
        except httpx.HTTPError as e:
            raise BankError(502, "bank_unreachable") from e
        if resp.status_code == 404:
            return None
        if resp.status_code != 200:
            code = {401: "unauthorized", 403: "forbidden", 429: "rate_limited"}.get(
                resp.status_code, f"bank_http_{resp.status_code}")
            raise BankError(resp.status_code, code)
        return resp.json()

    def me(self, token: str, request_id: str | None = None) -> dict:
        return self._get("/api/me", token, request_id)

    def transactions(self, token: str, request_id: str | None = None) -> list[dict]:
        return self._get("/api/transactions", token, request_id) or []

    def transaction(self, token: str, tx_id: int, request_id: str | None = None) -> dict | None:
        return self._get(f"/api/transactions/{int(tx_id)}", token, request_id)

    def admin_stats(self, token: str, request_id: str | None = None) -> dict:
        return {"ledger": self._get("/api/admin/stats", token, request_id),
                "pipeline": self._get("/api/admin/pipeline", token, request_id)}

    def login(self, username: str, password: str) -> str:
        try:
            resp = self.http.post("/api/auth/login", json={"username": username, "password": password})
        except httpx.HTTPError as e:
            raise BankError(502, "bank_unreachable") from e
        if resp.status_code != 200:
            raise BankError(resp.status_code, "login_failed")
        return resp.json()["accessToken"]
