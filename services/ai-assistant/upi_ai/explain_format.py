"""The prompt format of the payment explainer.

This module is the single source of truth for what the fine-tuned model sees:
finetune/generate_dataset.py builds its training data with these functions, and
the running service formats real transactions with the same ones. If the format
here changes, the model has to be fine-tuned again.
"""
from __future__ import annotations

from decimal import Decimal

SYSTEM_PROMPT = ("You explain offline UPI payments to bank customers in 2 or 3 short, plain sentences. "
                 "Use only the facts given. Say what happened, why, and what the customer can do next.")


def _amount(value) -> str:
    try:
        return f"₹{Decimal(str(value)):,.2f}"
    except Exception:
        return f"₹{value}"


def format_transaction(tx: dict) -> str:
    """Compact, stable text form of a TransactionView (the bank's JSON)."""
    history = tx.get("history") or []
    steps = [h.get("to") for h in history if h.get("to")]
    lines = [
        f"payment: #{tx.get('id')}",
        f"status: {tx.get('status')}",
        f"reason: {tx.get('failureReason') or 'none'}",
        f"from: {tx.get('senderVpa') or 'unknown'}",
        f"to: {tx.get('receiverVpa') or 'unknown'}",
        f"amount: {_amount(tx.get('amount')) if tx.get('amount') is not None else 'unknown'}",
        f"hops: {tx.get('hopCount', 0)}",
        f"bridge: {tx.get('bridgeNodeId') or 'unknown'}",
        f"path: {' -> '.join(steps) if steps else tx.get('status')}",
    ]
    return "\n".join(lines)


def messages_for(tx: dict) -> list[dict]:
    return [{"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": format_transaction(tx)}]
