"""MCP server: lets any MCP client (Claude Code, Claude Desktop, an IDE) use the bank.

It is a thin client of the gateway, logged in as one normal user, so it has exactly
that user's permissions: read their own account and payments, search the docs and
ask for explanations. It cannot move money. Tools are shared with the in-app agent
(upi_ai.tools), so both behave the same.

Run (stdio, for a local MCP client):
    UPI_BASE_URL=http://localhost:8088 UPI_USERNAME=alice UPI_PASSWORD=demo1234 \
        python -m upi_ai.mcp_server
Run over HTTP (streamable HTTP at http://127.0.0.1:8765/mcp):
    python -m upi_ai.mcp_server --http --port 8765
Register with Claude Code:
    claude mcp add upi-mesh -e UPI_BASE_URL=http://localhost:8088 -e UPI_USERNAME=alice \
        -e UPI_PASSWORD=demo1234 -- <path-to-venv-python> -m upi_ai.mcp_server
"""
from __future__ import annotations

import argparse
import os
import threading

import httpx
from mcp.server.mcpserver import MCPServer

from . import tools
from .auth import Principal
from .bank import Bank, BankError

INSTRUCTIONS = ("Tools for an offline UPI payments demo bank. You are logged in as one bank customer "
                "(or an admin). Use get_my_account and list_my_transactions for their data, "
                "get_transaction for one payment's full history, explain_transaction for a plain-words "
                "explanation, and search_payment_docs for rules and rejection reasons. All tools are read-only.")


class GatewaySession:
    """Logs in lazily, keeps the token, and logs in again once if it expires."""

    def __init__(self, base_url: str, username: str, password: str, transport: httpx.BaseTransport | None = None):
        self.base_url = base_url.rstrip("/")
        self.username, self.password = username, password
        self.bank = Bank(self.base_url, transport=transport)
        self.http = httpx.Client(base_url=self.base_url, timeout=httpx.Timeout(240.0, connect=2.0),
                                 transport=transport)
        self._lock = threading.Lock()
        self._principal: Principal | None = None

    def principal(self, fresh: bool = False) -> Principal:
        with self._lock:
            if self._principal is None or fresh:
                token = self.bank.login(self.username, self.password)
                me = self.bank.me(token)
                self._principal = Principal(me["username"], me["role"], me.get("vpa"), token)
            return self._principal

    def call(self, fn):
        """Run fn(principal); on a 401 (token expired or revoked) log in again and retry once."""
        try:
            return fn(self.principal())
        except BankError as e:
            if e.status != 401:
                raise
            return fn(self.principal(fresh=True))

    def ai_get(self, path: str, params: dict | None = None) -> dict:
        def go(p: Principal) -> dict:
            resp = self.http.get(path, params=params, headers={"Authorization": f"Bearer {p.token}"})
            if resp.status_code == 401:
                raise BankError(401, "unauthorized")
            body = resp.json() if resp.headers.get("content-type", "").startswith("application/json") else {}
            if resp.status_code != 200:
                return {"error": body.get("error", f"http_{resp.status_code}"),
                        "message": body.get("message", "The AI service could not answer.")}
            return body
        return self.call(go)

    def search_docs(self, query: str, k: int) -> list[dict]:
        body = self.ai_get("/api/ai/docs/search", {"q": query, "k": k})
        return body.get("results", [])

    def run_tool(self, name: str, args: dict) -> dict:
        def go(p: Principal) -> dict:
            ctx = tools.ToolContext(bank=self.bank, principal=p, search_docs=self.search_docs, caller="mcp")
            result = tools.run_tool(ctx, name, args)
            if result.get("error") == "unauthorized":
                raise BankError(401, "unauthorized")
            return result
        try:
            return self.call(go)
        except BankError as e:
            return {"error": e.code, "message": "Could not log in to the bank. Check UPI_USERNAME/UPI_PASSWORD."}


def build_server(session: GatewaySession) -> MCPServer:
    server = MCPServer("upi-offline-mesh", instructions=INSTRUCTIONS, version="1.0.0")

    @server.tool(description="The logged-in customer's account: UPI ID, name, balance, PIN lock state.")
    def get_my_account() -> dict:
        return session.run_tool("get_my_account", {})

    @server.tool(description="The customer's latest payments, newest first. "
                             "status: RECEIVED, DECRYPTED, SETTLED, REJECTED or FAILED (optional).")
    def list_my_transactions(limit: int = 10, status: str | None = None) -> dict:
        return session.run_tool("list_my_transactions", {"limit": limit, "status": status})

    @server.tool(description="One payment by number, with status, rejection reason and full history.")
    def get_transaction(id: int) -> dict:
        return session.run_tool("get_transaction", {"id": id})

    @server.tool(description="Search the bank's docs (RAG): payment rules, rejection reasons, limits, "
                             "security, architecture.")
    def search_payment_docs(query: str) -> dict:
        return session.run_tool("search_docs", {"query": query})

    @server.tool(description="A plain-words explanation of one payment, written by the bank's "
                             "fine-tuned explainer model (or a general model if it is not installed).")
    def explain_transaction(id: int) -> dict:
        return session.ai_get(f"/api/ai/explain/{int(id)}")

    @server.tool(description="ADMIN ONLY: payment counts by status and the settlement queue's state.")
    def get_system_stats() -> dict:
        return session.run_tool("get_system_stats", {})

    return server


def main() -> None:
    ap = argparse.ArgumentParser(description="MCP server for the offline UPI mesh bank")
    ap.add_argument("--http", action="store_true", help="serve streamable HTTP instead of stdio")
    ap.add_argument("--port", type=int, default=8765)
    args = ap.parse_args()
    import logging
    logging.getLogger("httpx").setLevel(logging.WARNING)
    session = GatewaySession(os.environ.get("UPI_BASE_URL", "http://localhost:8088"),
                             os.environ.get("UPI_USERNAME", "alice"),
                             os.environ.get("UPI_PASSWORD", "demo1234"))
    server = build_server(session)
    if args.http:
        server.run("streamable-http", host="127.0.0.1", port=args.port)
    else:
        server.run()


if __name__ == "__main__":
    main()
