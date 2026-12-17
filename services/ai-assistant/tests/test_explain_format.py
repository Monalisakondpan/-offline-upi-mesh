from conftest import tx
from upi_ai.explain_format import SYSTEM_PROMPT, format_transaction, messages_for


def test_format_is_stable_and_complete():
    text = format_transaction(tx(2, "REJECTED", "dave@demo", "carol@demo", 1000, "insufficient_funds"))
    assert text.splitlines() == [
        "payment: #2", "status: REJECTED", "reason: insufficient_funds", "from: dave@demo",
        "to: carol@demo", "amount: ₹1,000.00", "hops: 2", "bridge: phone-bridge",
        "path: RECEIVED -> DECRYPTED -> REJECTED"]


def test_missing_fields_do_not_crash():
    text = format_transaction({"id": 5, "status": "FAILED"})
    assert "reason: none" in text and "amount: unknown" in text and "path: FAILED" in text


def test_messages_shape():
    msgs = messages_for(tx(1, "SETTLED", "a@demo", "b@demo", 5))
    assert msgs[0] == {"role": "system", "content": SYSTEM_PROMPT} and msgs[1]["role"] == "user"
