"""Builds the fine-tuning dataset for the payment explainer.

Each example is one payment (formatted exactly like the running service formats a real
one, via upi_ai.explain_format) and the explanation we want: what happened, why, and
what to do next, in 2-3 plain sentences. The targets are written from the bank's real
rules (docs/payment-rules.md), with several phrasings per case so the model learns the
style rather than one sentence.

    python finetune/generate_dataset.py            # -> finetune/data/train.jsonl, eval.jsonl
"""
from __future__ import annotations

import argparse
import json
import random
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "services" / "ai-assistant"))
from upi_ai.explain_format import messages_for  # noqa: E402

sys.path.insert(0, str(Path(__file__).resolve().parent))
from scoring import score  # noqa: E402

NAMES = ["alice", "bob", "carol", "dave", "esha", "farhan", "gita", "harsh", "isha", "jay", "kavya", "lalit",
         "meera", "nikhil", "omkar", "priya", "rahul", "sana", "tanvi", "uday", "vikram", "zara"]
BRIDGES = ["phone-bridge", "phone-ravi", "phone-shop", "phone-bus-stop", "phone-gate"]


def money(a: float) -> str:
    return f"₹{a:,.2f}"


# reason -> (status, path, [templates]). Placeholders: {id} {amt} {frm} {to} {hops} {bridge} {phones}
CASES: dict[str, tuple[str, list[str], list[str]]] = {
    "settled": ("SETTLED", ["RECEIVED", "DECRYPTED", "SETTLED"], [
        "Payment #{id} of {amt} from {frm} to {to} went through. It travelled over {phones} while offline "
        "and settled as soon as {bridge} reached the internet. Nothing more to do.",
        "Good news: payment #{id} of {amt} to {to} is complete. It was carried over {phones} and settled "
        "when {bridge} came online, so {to} has the money.",
        "Payment #{id} ({amt}, {frm} to {to}) settled successfully after {phones} carried it to {bridge}. "
        "No action is needed.",
    ]),
    "insufficient_funds": ("REJECTED", ["RECEIVED", "DECRYPTED", "REJECTED"], [
        "Payment #{id} of {amt} to {to} was rejected because {frm} did not have enough balance when it "
        "reached the bank, so no money moved. Add money or send a smaller amount, then try again.",
        "Payment #{id} ({amt} from {frm} to {to}) did not go through: the balance was too low when the "
        "bank settled it. Nothing was deducted; top up the account and send it again.",
        "The bank rejected payment #{id} of {amt} because there was not enough money in {frm}'s account "
        "at that moment. No money moved. Earlier payments may have used the balance first.",
    ]),
    "invalid_pin": ("REJECTED", ["RECEIVED", "DECRYPTED", "REJECTED"], [
        "Payment #{id} of {amt} from {frm} to {to} was rejected because the UPI PIN was wrong, so no money "
        "moved. Send it again with the correct PIN; after 3 wrong PINs in a row the PIN is locked.",
        "Payment #{id} ({amt} to {to}) was rejected at the PIN check: the UPI PIN entered was incorrect. Nothing was "
        "deducted. Try again carefully, because 3 wrong PINs in a row lock the PIN.",
    ]),
    "invalid_pin_now_locked": ("REJECTED", ["RECEIVED", "DECRYPTED", "REJECTED"], [
        "Payment #{id} of {amt} to {to} was rejected because the UPI PIN was wrong for the 3rd time in a row, "
        "so the PIN is now locked. No money moved. Ask an admin to unlock the PIN before paying again.",
        "Payment #{id} ({amt} from {frm}) was rejected for a wrong UPI PIN, the third wrong try in a row, so "
        "the PIN has been locked. Nothing was deducted; an admin must unlock it.",
    ]),
    "pin_locked": ("REJECTED", ["RECEIVED", "DECRYPTED", "REJECTED"], [
        "Payment #{id} of {amt} to {to} was rejected because {frm}'s UPI PIN is locked after too many wrong "
        "tries. No money moved. An admin must unlock the PIN; then send the payment again.",
        "Payment #{id} ({amt}) could not settle: the PIN on {frm} is locked, so every payment is refused even "
        "with the right PIN. Ask an admin to unlock it. Nothing was deducted.",
    ]),
    "unknown_sender": ("REJECTED", ["RECEIVED", "DECRYPTED", "REJECTED"], [
        "Payment #{id} of {amt} was rejected because the sender's UPI ID {frm} does not exist at the bank. "
        "No money moved. Check the account the payment was made from.",
    ]),
    "unknown_receiver": ("REJECTED", ["RECEIVED", "DECRYPTED", "REJECTED"], [
        "Payment #{id} of {amt} from {frm} was rejected because the receiver's UPI ID {to} does not exist. "
        "No money moved. Check the UPI ID and send it again.",
        "Payment #{id} ({amt}) was refused: there is no account with the UPI ID {to}. Nothing was deducted; "
        "please check the receiver's UPI ID.",
    ]),
    "self_transfer": ("REJECTED", ["RECEIVED", "DECRYPTED", "REJECTED"], [
        "Payment #{id} of {amt} was rejected because the sender and receiver are the same account ({frm}). "
        "No money moved. Choose a different receiver.",
    ]),
    "invalid_amount": ("REJECTED", ["RECEIVED", "DECRYPTED", "REJECTED"], [
        "Payment #{id} from {frm} to {to} was rejected because the amount was zero or negative. No money "
        "moved. Enter an amount above zero and try again.",
    ]),
    "amount_exceeds_limit": ("REJECTED", ["RECEIVED", "DECRYPTED", "REJECTED"], [
        "Payment #{id} of {amt} to {to} was rejected because it is above the ₹1,00,000 limit for one offline "
        "payment. No money moved. Split it into smaller payments.",
        "Payment #{id} ({amt}) was refused: offline payments are limited to ₹1,00,000 each. Nothing was "
        "deducted; send a smaller amount.",
    ]),
    "decryption_failed": ("FAILED", ["RECEIVED", "FAILED"], [
        "Payment #{id} failed because the bank could not decrypt the packet: it was damaged or tampered with "
        "on the way. No money moved. Please make the payment again.",
        "Payment #{id} could not be read by the bank. Its encryption check failed, which means the packet was "
        "changed or corrupted in transit. Nothing was deducted; send it again.",
    ]),
    "stale_packet": ("FAILED", ["RECEIVED", "DECRYPTED", "FAILED"], [
        "Payment #{id} of {amt} to {to} failed because it reached the bank more than 24 hours after it was "
        "signed, and old payments are refused to stop replays. No money moved. Make the payment again.",
    ]),
    "future_dated": ("FAILED", ["RECEIVED", "DECRYPTED", "FAILED"], [
        "Payment #{id} of {amt} failed because its signing time is in the future, which means the phone's "
        "clock is wrong. No money moved. Fix the phone's date and time and pay again.",
    ]),
    "abandoned": ("FAILED", ["RECEIVED", "DECRYPTED", "FAILED"], [
        "Payment #{id} of {amt} was closed as abandoned: it was stuck in processing for over 15 minutes, so "
        "the bank stopped it to make sure it can never settle twice. No money moved. Please pay again.",
    ]),
    "internal_error": ("FAILED", ["RECEIVED", "FAILED"], [
        "Payment #{id} of {amt} failed because of a temporary server error. No money moved, and the phone can upload "
        "it again later.",
    ]),
    "malformed_amount": ("FAILED", ["RECEIVED", "FAILED"], [
        "Payment #{id} failed because the amount inside the packet was not in a valid format. No money moved. "
        "Please make the payment again from the app.",
    ]),
    "processing": ("DECRYPTED", ["RECEIVED", "DECRYPTED"], [
        "Payment #{id} of {amt} to {to} has reached the bank and is being settled right now. Check again in "
        "a moment; no action is needed.",
    ]),
}


def make_example(reason: str, rng: random.Random) -> dict:
    status, path, templates = CASES[reason]
    frm, to = rng.sample(NAMES, 2)
    if reason == "self_transfer":
        to = frm
    amount = {"amount_exceeds_limit": rng.choice([150000, 250000, 100500.5]),
              "invalid_amount": 0}.get(reason, round(rng.choice([rng.uniform(1, 500), rng.uniform(500, 20000)]),
                                                     rng.choice([0, 2])))
    if reason in ("decryption_failed", "malformed_amount"):
        amount = None          # the bank never learns a valid amount from such a packet
    hops = rng.randint(1, 6)
    tx = {"id": rng.randint(1, 99999), "status": status,
          "failureReason": None if reason in ("settled", "processing") else reason,
          "senderVpa": f"{frm}@demo", "receiverVpa": f"{to}@demo", "amount": amount, "hopCount": hops,
          "bridgeNodeId": rng.choice(BRIDGES), "history": [{"to": s} for s in path]}
    if reason == "decryption_failed":            # nothing inside the packet could be read
        tx["senderVpa"] = tx["receiverVpa"] = None
    target = rng.choice(templates).format(
        id=tx["id"], amt=money(amount) if amount is not None else "unknown", frm=tx["senderVpa"], to=tx["receiverVpa"], hops=hops,
        bridge=tx["bridgeNodeId"], phones="1 phone" if hops == 1 else f"{hops} phones")
    return {"tx": tx, "messages": messages_for(tx) + [{"role": "assistant", "content": target}]}


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--train", type=int, default=1200)
    ap.add_argument("--eval", type=int, default=120)
    ap.add_argument("--seed", type=int, default=42)
    ap.add_argument("--out", default=str(Path(__file__).parent / "data"))
    args = ap.parse_args()

    rng = random.Random(args.seed)
    # Weight the common cases, but make sure every reason appears.
    weights = {r: 1.0 for r in CASES} | {"settled": 4, "insufficient_funds": 3, "invalid_pin": 2}
    reasons, w = list(weights), list(weights.values())
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    for split, n in (("train", args.train), ("eval", args.eval)):
        cover = reasons if n >= len(reasons) else rng.sample(reasons, n)   # every reason, when room
        rows = [make_example(r, rng) for r in cover] + \
               [make_example(rng.choices(reasons, w)[0], rng) for _ in range(n - len(cover))]
        rng.shuffle(rows)
        with open(out / f"{split}.jsonl", "w", encoding="utf-8") as f:
            for row in rows:
                f.write(json.dumps(row, ensure_ascii=False) + "\n")
        # The targets must score perfectly on our own metric, or the metric (or a template) is wrong.
        worst = min(score(r["messages"][-1]["content"], r["tx"])["score"] for r in rows)
        assert worst == 1.0, f"a target answer fails scoring.py (score {worst})"
        print(f"{split}: {len(rows)} examples -> {out / f'{split}.jsonl'} (targets score 1.00)")


if __name__ == "__main__":
    main()
