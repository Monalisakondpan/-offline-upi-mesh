import fakeredis
import pytest

from conftest import ISSUER, SECRET, make_token
from upi_ai.auth import REVOKED_PREFIX, AuthError, bearer, verify
from upi_ai.ratelimit import RateLimiter


def test_valid_token_gives_principal():
    p = verify(make_token("bob", "USER", "bob@demo"), SECRET, ISSUER)
    assert (p.username, p.role, p.vpa, p.is_admin) == ("bob", "USER", "bob@demo", False)


def test_admin_token():
    assert verify(make_token("admin", "ADMIN", None), SECRET, ISSUER).is_admin


@pytest.mark.parametrize("token", [
    make_token(secret="another-secret-0123456789abcdef01234"),   # forged
    make_token(issuer="someone-else"),                          # wrong issuer
    make_token(exp_in=-10),                                     # expired
    "not.a.jwt",
])
def test_bad_tokens_are_refused(token):
    with pytest.raises(AuthError):
        verify(token, SECRET, ISSUER)


def test_logged_out_token_is_refused():
    r = fakeredis.FakeRedis()
    token = make_token(jti="abc-123")
    assert verify(token, SECRET, ISSUER, r).username == "alice"
    r.set(REVOKED_PREFIX + "abc-123", 1)          # what payment-service writes on logout
    with pytest.raises(AuthError, match="revoked"):
        verify(token, SECRET, ISSUER, r)


def test_redis_down_fails_open_for_revocation_check():
    class Broken:
        def exists(self, _):
            raise ConnectionError("down")
    assert verify(make_token(), SECRET, ISSUER, Broken()).username == "alice"


def test_bearer_header_parsing():
    assert bearer("Bearer abc") == "abc"
    for bad in (None, "", "Basic abc"):
        with pytest.raises(AuthError):
            bearer(bad)


def test_rate_limiter_per_user_window():
    limiter = RateLimiter(fakeredis.FakeRedis(), per_minute=2)
    assert limiter.allow("alice")[0] and limiter.allow("alice")[0]
    allowed, retry = limiter.allow("alice")
    assert not allowed and 1 <= retry <= 61
    assert limiter.allow("bob")[0]               # separate bucket per user


def test_rate_limiter_fails_open_without_redis():
    class Broken:
        def pipeline(self):
            raise ConnectionError("down")
    assert RateLimiter(Broken(), 1).allow("x") == (True, 0)
    assert RateLimiter(None, 1).allow("x") == (True, 0)
