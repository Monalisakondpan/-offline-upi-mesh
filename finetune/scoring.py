"""How good is an explanation? A fact-based score that needs no second LLM as judge.

For each payment we check that the explanation:
  1. names the payment number,
  2. states the amount (when the payment has one),
  3. gives the right outcome (went through / rejected / failed / in progress),
  4. gives the right reason (keywords per rejection reason),
  5. stays short (at most 3 sentences, at most 70 words) - the style we trained for.
Score = checks passed / checks applicable; the run's score is the mean. Used for the
base model, the fine-tuned model and the few-shot llama3.2 baseline alike.
"""
from __future__ import annotations

import re

OUTCOME = {
    "SETTLED": ["went through", "settled", "complete", "successful"],
    "REJECTED": ["rejected", "refused", "did not go through", "declined", "could not settle"],
    "FAILED": ["failed", "could not be read", "closed", "abandoned"],
    "DECRYPTED": ["being settled", "being processed", "processing", "in progress"],
    "RECEIVED": ["being settled", "being processed", "processing", "in progress"],
}
REASON = {
    "insufficient_funds": ["enough", "balance", "insufficient", "too low"],
    "invalid_pin": ["pin"],
    "invalid_pin_now_locked": ["locked"],
    "pin_locked": ["locked"],
    "unknown_sender": ["does not exist", "doesn't exist", "no account", "unknown"],
    "unknown_receiver": ["does not exist", "doesn't exist", "no account", "unknown", "check the"],
    "self_transfer": ["same account", "yourself", "same"],
    "invalid_amount": ["zero", "negative", "invalid amount"],
    "amount_exceeds_limit": ["limit", "1,00,000", "100,000", "100000"],
    "decryption_failed": ["decrypt", "tamper", "damaged", "corrupt", "changed"],
    "stale_packet": ["24 hours", "old", "too late", "stale"],
    "future_dated": ["future", "clock"],
    "abandoned": ["stuck", "abandoned", "15 minutes"],
    "internal_error": ["error", "temporary"],
    "malformed_amount": ["format", "invalid", "malformed"],
}


def _amount_forms(amount) -> list[str]:
    a = float(amount)
    forms = {f"{a:,.2f}", f"{a:.2f}"}
    if a == int(a):
        forms |= {f"{int(a):,}", str(int(a))}
    return list(forms)


def score(answer: str, tx: dict) -> dict:
    text = answer.lower()
    checks = {"names_payment": str(tx["id"]) in answer.replace(",", "")}
    if tx.get("amount"):
        checks["amount"] = any(f in answer for f in _amount_forms(tx["amount"]))
    checks["outcome"] = any(w in text for w in OUTCOME.get(tx["status"], []))
    reason = tx.get("failureReason")
    if reason in REASON:
        checks["reason"] = any(w in text for w in REASON[reason])
    sentences = [s for s in re.split(r"(?<=[.!?])\s+", answer.strip()) if s]
    checks["concise"] = 1 <= len(sentences) <= 3 and len(answer.split()) <= 70
    return {"score": sum(checks.values()) / len(checks), "checks": checks}


def summarize(results: list[dict]) -> dict:
    n = len(results) or 1
    keys = sorted({k for r in results for k in r["checks"]})
    per_check = {k: round(sum(r["checks"].get(k, False) for r in results if k in r["checks"])
                          / max(1, sum(k in r["checks"] for r in results)), 3) for k in keys}
    return {"examples": len(results), "mean_score": round(sum(r["score"] for r in results) / n, 3),
            "per_check": per_check}
