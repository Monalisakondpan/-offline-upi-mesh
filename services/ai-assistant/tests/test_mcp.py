"""The MCP server, driven by a real MCP client in-process, against the fake bank."""
import json

import anyio
import httpx
import jwt

from conftest import SECRET
from upi_ai.mcp_server import GatewaySession, build_server


def make_session(fake_bank, user="alice", password="demo1234", ai_handler=None):
    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path.startswith("/api/ai/") and ai_handler:
            return ai_handler(request)
        return fake_bank.handler(request)
    return GatewaySession("http://gateway.test", user, password, transport=httpx.MockTransport(handler))


def call(server, tool, args=None):
    from mcp import Client

    async def go():
        async with Client(server) as client:
            names = [t.name for t in (await client.list_tools()).tools]
            result = await client.call_tool(tool, args or {})
            return names, result
    return anyio.run(go)


def payload(result) -> dict:
    if getattr(result, "structured_content", None):
        sc = result.structured_content
        return sc.get("result", sc) if isinstance(sc, dict) else sc
    return json.loads(result.content[0].text)


def test_lists_all_tools_and_reads_own_account(fake_bank):
    names, result = call(build_server(make_session(fake_bank)), "get_my_account")
    assert set(names) == {"get_my_account", "list_my_transactions", "get_transaction",
                          "search_payment_docs", "explain_transaction", "get_system_stats"}
    assert payload(result)["vpa"] == "alice@demo"


def test_cannot_read_other_users_payment(fake_bank):
    _, result = call(build_server(make_session(fake_bank)), "get_transaction", {"id": 2})
    assert payload(result)["error"] == "not_found"


def test_admin_tool_refused_for_a_user(fake_bank):
    _, result = call(build_server(make_session(fake_bank)), "get_system_stats")
    assert payload(result)["error"] == "unknown_tool"


def test_admin_tool_works_for_admin(fake_bank):
    _, result = call(build_server(make_session(fake_bank, "admin")), "get_system_stats")
    assert payload(result)["ledger"]["total"] == 3


def test_relogs_in_once_when_token_is_revoked(fake_bank):
    session = make_session(fake_bank)
    server = build_server(session)
    call(server, "get_my_account")
    fake_bank.revoked_tokens.add(session.principal().token)       # e.g. logged out elsewhere
    _, result = call(server, "list_my_transactions", {"limit": 5})
    assert payload(result)["count"] == 2
    assert fake_bank.logins == 2


def test_wrong_password_is_reported_not_crashed(fake_bank):
    _, result = call(build_server(make_session(fake_bank, password="nope")), "get_my_account")
    assert payload(result)["error"] == "login_failed"


def test_docs_and_explain_go_through_the_ai_service_with_the_users_token(fake_bank):
    seen = []

    def ai(request: httpx.Request) -> httpx.Response:
        token = request.headers["authorization"].removeprefix("Bearer ")
        seen.append((request.url.path, jwt.decode(token, SECRET.encode(), algorithms=["HS256"],
                                                  options={"verify_iss": False})["sub"]))
        if request.url.path == "/api/ai/docs/search":
            return httpx.Response(200, json={"results": [{"source": "payment-rules.md", "section": "PIN",
                                                          "text": "3 wrong PINs lock it."}]})
        return httpx.Response(200, json={"paymentId": 3, "explanation": "Wrong PIN.", "fineTuned": True})

    server = build_server(make_session(fake_bank, ai_handler=ai))
    _, docs = call(server, "search_payment_docs", {"query": "pin"})
    _, expl = call(server, "explain_transaction", {"id": 3})
    assert payload(docs)["results"][0]["source"] == "payment-rules.md"
    assert payload(expl)["explanation"] == "Wrong PIN."
    assert seen == [("/api/ai/docs/search", "alice"), ("/api/ai/explain/3", "alice")]
