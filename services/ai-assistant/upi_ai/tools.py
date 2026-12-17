"""The tools an AI can use, shared by the in-app agent and the MCP server.

All tools are READ-ONLY: none can move money, unlock a PIN or change anything.
Each one goes to the bank with the caller's own token, so the bank's ownership
rules apply. Results are trimmed to what a model needs, which keeps a 3B
model's context small and leaves out fields like packet hashes.
"""
from __future__ import annotations

import json
from dataclasses import dataclass
from typing import Callable

from . import metrics
from .auth import Principal
from .bank import Bank, BankError

STATUSES = ["RECEIVED", "DECRYPTED", "SETTLED", "REJECTED", "FAILED"]
MAX_RESULT_CHARS = 3500


@dataclass
class ToolContext:
    bank: Bank
    principal: Principal
    search_docs: Callable[[str, int], list[dict]]     # query, k -> [{source, section, text, ...}]
    request_id: str | None = None
    caller: str = "agent"                             # "agent" or "mcp", for metrics


def _tx_summary(tx: dict) -> dict:
    return {"id": tx.get("id"), "status": tx.get("status"), "reason": tx.get("failureReason"),
            "from": tx.get("senderVpa"), "to": tx.get("receiverVpa"), "amount": tx.get("amount"),
            "signedAt": tx.get("signedAt"), "completedAt": tx.get("completedAt")}


def get_my_account(ctx: ToolContext) -> dict:
    me = ctx.bank.me(ctx.principal.token, ctx.request_id)
    acc = me.get("account") or {}
    return {"username": me.get("username"), "role": me.get("role"), "vpa": me.get("vpa"),
            "name": acc.get("holderName"), "balance": acc.get("balance"),
            "pinLocked": acc.get("pinLocked"), "wrongPinAttempts": acc.get("pinFailedAttempts")}


def list_my_transactions(ctx: ToolContext, limit: int = 10, status: str | None = None) -> dict:
    txs = ctx.bank.transactions(ctx.principal.token, ctx.request_id)
    if status:
        status = status.upper()
        if status not in STATUSES:
            return {"error": f"status must be one of {STATUSES}"}
        txs = [t for t in txs if t.get("status") == status]
    limit = max(1, min(int(limit or 10), 20))
    return {"count": len(txs[:limit]), "transactions": [_tx_summary(t) for t in txs[:limit]]}


def get_transaction(ctx: ToolContext, id: int) -> dict:
    tx = ctx.bank.transaction(ctx.principal.token, int(id), ctx.request_id)
    if tx is None:
        return {"error": "not_found", "message": f"No payment #{id} that you are allowed to see."}
    out = _tx_summary(tx)
    out.update({"hops": tx.get("hopCount"), "bridge": tx.get("bridgeNodeId"),
                "history": [{"to": h.get("to"), "reason": h.get("reason"), "at": h.get("at")}
                            for h in tx.get("history") or []]})
    return out


def search_docs(ctx: ToolContext, query: str) -> dict:
    hits = ctx.search_docs(query, 3)
    return {"results": [{"source": h["source"], "section": h["section"], "text": h["text"]} for h in hits]}


def get_system_stats(ctx: ToolContext) -> dict:
    if not ctx.principal.is_admin:
        return {"error": "forbidden", "message": "Only an admin can see system statistics."}
    return ctx.bank.admin_stats(ctx.principal.token, ctx.request_id)


# ----------------------------------------------------------------- specs (Ollama / OpenAI format)
def _spec(name: str, description: str, properties: dict | None = None, required: list[str] | None = None) -> dict:
    return {"type": "function", "function": {
        "name": name, "description": description,
        "parameters": {"type": "object", "properties": properties or {}, "required": required or []}}}


SPECS = {
    "get_my_account": _spec(
        "get_my_account", "The logged-in user's own account: UPI ID, name, balance and whether the PIN is locked."),
    "list_my_transactions": _spec(
        "list_my_transactions", "The user's latest payments (sent or received), newest first.",
        {"limit": {"type": "integer", "description": "How many, 1-20. Default 10."},
         "status": {"type": "string", "enum": STATUSES, "description": "Only payments with this status."}}),
    "get_transaction": _spec(
        "get_transaction", "One payment by its number, with its status, rejection reason and full history.",
        {"id": {"type": "integer", "description": "The payment number, e.g. 12 for payment #12."}}, ["id"]),
    "search_docs": _spec(
        "search_docs", "Search the bank's documentation: payment rules, what each rejection reason means, "
                       "limits, security and how the offline mesh works.",
        {"query": {"type": "string", "description": "What to look up, e.g. 'insufficient_funds' or 'PIN locked'."}},
        ["query"]),
    "get_system_stats": _spec(
        "get_system_stats", "ADMIN ONLY. Payment counts by status and the settlement queue's state."),
}

IMPLS: dict[str, Callable[..., dict]] = {
    "get_my_account": get_my_account,
    "list_my_transactions": list_my_transactions,
    "get_transaction": get_transaction,
    "search_docs": search_docs,
    "get_system_stats": get_system_stats,
}


def specs_for(principal: Principal) -> list[dict]:
    """Least privilege: a USER is not even offered the admin tool."""
    return [s for name, s in SPECS.items() if principal.is_admin or name != "get_system_stats"]


def run_tool(ctx: ToolContext, name: str, args: dict | None) -> dict:
    """Execute one tool call from a model. Never raises: errors come back as data the
    model can read and explain, so one bad call does not end the conversation."""
    allowed = {s["function"]["name"] for s in specs_for(ctx.principal)}
    if name not in allowed:
        metrics.TOOL_CALLS.labels(name if name in IMPLS else "unknown", ctx.caller, "refused").inc()
        return {"error": "unknown_tool", "message": f"There is no tool called {name!r} for you."}
    args = {k: v for k, v in (args or {}).items() if v not in (None, "")}
    try:
        result = IMPLS[name](ctx, **args)
        outcome = "error" if "error" in result else "ok"
    except TypeError:
        result, outcome = {"error": "bad_arguments", "message": f"Wrong arguments for {name}: {list(args)}"}, "error"
    except (ValueError, KeyError):
        result, outcome = {"error": "bad_arguments", "message": "An argument has the wrong type."}, "error"
    except BankError as e:
        result, outcome = {"error": e.code, "message": "The bank refused or could not answer."}, "error"
    metrics.TOOL_CALLS.labels(name, ctx.caller, outcome).inc()
    return result


def to_text(result: dict) -> str:
    text = json.dumps(result, ensure_ascii=False, default=str)
    return text if len(text) <= MAX_RESULT_CHARS else text[:MAX_RESULT_CHARS] + "…(truncated)"
