"""Explains one payment in plain words.

Model routing: the fine-tuned model ("upi-explainer", see finetune/) is used when it
is installed in Ollama. Otherwise the general chat model is used with a few worked
examples in the prompt (few-shot). The response says which one answered, so the
two can be compared side by side in the dashboard.
"""
from __future__ import annotations

import time

from .explain_format import SYSTEM_PROMPT, format_transaction, messages_for
from .ollama import Ollama

_FEW_SHOT = [
    ({"id": 7, "status": "SETTLED", "failureReason": None, "senderVpa": "alice@demo", "receiverVpa": "bob@demo",
      "amount": 250, "hopCount": 2, "bridgeNodeId": "phone-bridge",
      "history": [{"to": "RECEIVED"}, {"to": "DECRYPTED"}, {"to": "SETTLED"}]},
     "Payment #7 of ₹250.00 from alice@demo to bob@demo went through. It travelled over 2 phones "
     "while offline and settled as soon as phone-bridge reached the internet. Nothing more to do."),
    ({"id": 9, "status": "REJECTED", "failureReason": "invalid_pin", "senderVpa": "bob@demo",
      "receiverVpa": "carol@demo", "amount": 40, "hopCount": 1, "bridgeNodeId": "phone-bridge",
      "history": [{"to": "RECEIVED"}, {"to": "DECRYPTED"}, {"to": "REJECTED"}]},
     "Payment #9 of ₹40.00 from bob@demo to carol@demo was rejected because the UPI PIN was wrong, "
     "so no money moved. Send it again with the correct PIN; after 3 wrong PINs in a row the PIN is locked."),
]


def explain(tx: dict, ollama: Ollama, explain_model: str, fallback_model: str) -> dict:
    started = time.perf_counter()
    fine_tuned = ollama.has_model(explain_model)
    if fine_tuned:
        model, messages = explain_model, messages_for(tx)
    else:
        model = fallback_model
        messages = [{"role": "system", "content": SYSTEM_PROMPT}]
        for example, answer in _FEW_SHOT:
            messages += [{"role": "user", "content": format_transaction(example)},
                         {"role": "assistant", "content": answer}]
        messages.append({"role": "user", "content": format_transaction(tx)})
    msg = ollama.chat(model, messages, options={"num_predict": 160})
    return {"paymentId": tx.get("id"), "explanation": (msg.get("content") or "").strip(),
            "model": model, "fineTuned": fine_tuned, "ms": int((time.perf_counter() - started) * 1000)}
