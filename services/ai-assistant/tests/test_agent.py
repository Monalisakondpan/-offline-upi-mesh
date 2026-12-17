"""The agent loop against a scripted model: tools run with the user's own token,
ownership is enforced by the bank, and the loop is bounded."""
from conftest import make_token
from upi_ai.agent import Agent, facts_text
from upi_ai.auth import Principal
from upi_ai.tools import ToolContext, run_tool, specs_for


def ctx_for(bank, role="USER", user="alice", vpa="alice@demo", docs=None):
    token = make_token(user, role, vpa)
    p = Principal(user, role, vpa, token)
    search = docs or (lambda q, k: [{"source": "payment-rules.md", "section": "Why was my payment rejected?",
                                     "text": "insufficient_funds: the balance was lower than the amount."}])
    return ToolContext(bank=bank, principal=p, search_docs=search, request_id="req-1")


def called(out):
    """Tool calls the model decided on (not the pre-fetched context)."""
    return [s for s in out.steps if not s.prefetched]


def test_agent_looks_up_payment_then_docs_then_answers(fake_ollama, fake_bank):
    fake_ollama.reply(tool_calls=[("get_transaction", {"id": 3})])
    fake_ollama.reply(tool_calls=[("search_docs", {"query": "invalid_pin"})])
    fake_ollama.reply("Payment #3 of ₹40 was rejected because the UPI PIN was wrong.")
    ctx = ctx_for(fake_bank.client())

    out = Agent(fake_ollama.client(), "llama3.2:3b").ask("Why did payment 3 fail?", ctx)

    assert out.answer.startswith("Payment #3")
    assert [s.tool for s in out.steps if s.prefetched] == ["get_my_account", "list_my_transactions", "search_docs"]
    assert out.steps[2].args == {"query": "Why did payment 3 fail?"}     # RAG on every question
    assert [s.tool for s in called(out)] == ["get_transaction", "search_docs"]
    assert called(out)[0].result["reason"] == "invalid_pin"
    assert out.sources == [{"source": "payment-rules.md", "section": "Why was my payment rejected?"}]
    assert out.turns == 3
    # the bank saw the user's own token and the request id
    bank_req = fake_bank.requests[0]
    assert bank_req.headers["authorization"] == f"Bearer {ctx.principal.token}"
    assert bank_req.headers["x-request-id"] == "req-1"
    # tool results went back to the model marked as data
    tool_msgs = [m for m in fake_ollama.chat_requests[-1]["messages"] if m["role"] == "tool"]
    assert tool_msgs[0]["content"].startswith('<tool_result name="get_transaction">')


def test_user_cannot_read_someone_elses_payment(fake_ollama, fake_bank):
    """Payment #2 is Dave's. Alice's agent asks for it; the bank says 404 and the agent says so."""
    fake_ollama.reply(tool_calls=[("get_transaction", {"id": 2})])
    fake_ollama.reply("I can't find payment #2 among your payments.")
    out = Agent(fake_ollama.client(), "m").ask("Show payment 2", ctx_for(fake_bank.client()))
    assert called(out)[0].result["error"] == "not_found"
    assert "amount" not in called(out)[0].result


def test_user_is_not_offered_the_admin_tool_and_cannot_call_it(fake_bank):
    user_ctx = ctx_for(fake_bank.client())
    assert "get_system_stats" not in [s["function"]["name"] for s in specs_for(user_ctx.principal)]
    assert run_tool(user_ctx, "get_system_stats", {})["error"] == "unknown_tool"
    admin_ctx = ctx_for(fake_bank.client(), role="ADMIN", user="admin", vpa=None)
    assert run_tool(admin_ctx, "get_system_stats", {})["ledger"]["total"] == 3


def test_tool_call_written_as_json_text_is_understood(fake_ollama, fake_bank):
    fake_ollama.reply('Let me check. {"name": "get_transaction", "parameters": {"id": 1}}')
    fake_ollama.reply("Payment #1 settled.")
    out = Agent(fake_ollama.client(), "m").ask("payment 1?", ctx_for(fake_bank.client()))
    assert [s.tool for s in called(out)] == ["get_transaction"]
    assert called(out)[0].result["status"] == "SETTLED"


def test_loop_is_bounded_and_repeated_calls_are_not_rerun(fake_ollama, fake_bank):
    for _ in range(3):
        fake_ollama.reply(tool_calls=[("list_my_transactions", {"limit": 3})])
    fake_ollama.reply("Here are your payments.")          # the forced final answer
    out = Agent(fake_ollama.client(), "m", max_steps=3).ask("list", ctx_for(fake_bank.client()))
    assert out.answer == "Here are your payments."
    assert out.turns == 4
    assert "tools" not in fake_ollama.chat_requests[-1]   # final turn: no tools offered
    assert called(out)[1].result == called(out)[0].result  # repeat answered from memory
    bank_calls = [r for r in fake_bank.requests if r.url.path == "/api/transactions"]
    assert len(bank_calls) == 2                           # the pre-fetch + the first real call


def test_bad_arguments_come_back_as_data(fake_bank):
    ctx = ctx_for(fake_bank.client())
    assert run_tool(ctx, "get_transaction", {"id": "abc"})["error"] == "bad_arguments"
    assert run_tool(ctx, "get_transaction", {"nope": 1})["error"] == "bad_arguments"
    assert run_tool(ctx, "list_my_transactions", {"status": "WEIRD"})["error"].startswith("status must be")
    assert run_tool(ctx, "delete_everything", {})["error"] == "unknown_tool"


def test_list_filters_by_status(fake_bank):
    ctx = ctx_for(fake_bank.client())
    out = run_tool(ctx, "list_my_transactions", {"status": "rejected"})
    assert [t["id"] for t in out["transactions"]] == [3]


def test_prefetched_facts_are_plain_sentences_next_to_the_question(fake_ollama, fake_bank):
    fake_ollama.reply("Your balance is ₹2,750.00.")
    Agent(fake_ollama.client(), "m").ask("What is my balance?", ctx_for(fake_bank.client()))
    user_turn = fake_ollama.chat_requests[0]["messages"][1]["content"]
    assert "balance ₹2,750.00" in user_turn
    assert "- Payment #3 (2026-12-16): you SENT ₹40.00 to carol@demo. Status REJECTED, reason invalid_pin." in user_turn
    assert "- Payment #1 (2026-12-16): you SENT ₹500.00 to bob@demo. Status SETTLED." in user_turn
    assert user_turn.endswith("QUESTION: What is my balance?")
    assert "#2" not in user_turn                          # Dave's payment never reaches Alice's prompt


def test_admin_gets_bank_totals_as_facts(fake_ollama, fake_bank):
    fake_ollama.reply("1 payment settled.")
    out = Agent(fake_ollama.client(), "m").ask("totals?", ctx_for(fake_bank.client(), "ADMIN", "admin", None))
    assert [s.tool for s in out.steps] == ["get_system_stats", "search_docs"]
    assert "3 payments in total (SETTLED 1, REJECTED 2)" in fake_ollama.chat_requests[0]["messages"][1]["content"]


def test_facts_text_handles_errors_and_empty_lists():
    assert facts_text("list_my_transactions", {"count": 0, "transactions": []}) == "You have no payments yet."
    assert facts_text("get_my_account", {"error": "bank_unreachable", "message": "down"}).startswith("(Could not")
    assert "no bank account" in facts_text("get_my_account", {"username": "admin", "role": "ADMIN", "vpa": None})


def test_doc_passages_reach_the_model_as_facts(fake_ollama, fake_bank):
    fake_ollama.reply("It means the balance was too low.")
    out = Agent(fake_ollama.client(), "m").ask("What does insufficient_funds mean?", ctx_for(fake_bank.client()))
    user_turn = fake_ollama.chat_requests[0]["messages"][1]["content"]
    assert "Relevant passages from the bank's documentation:" in user_turn
    assert "[1] Why was my payment rejected?: insufficient_funds" in user_turn
    assert out.sources == [{"source": "payment-rules.md", "section": "Why was my payment rejected?"}]
