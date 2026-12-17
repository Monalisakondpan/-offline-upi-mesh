"""Verifies the same JWTs payment-service issues (HS256, issuer upi-offline-mesh).

The assistant never trusts a token's claims for data access: every lookup it
makes is sent to the bank WITH the caller's own token, so the bank applies its
normal ownership rules. The claims here are only used to pick which tools to
offer (admins get one more) and for the per-user rate limit.
"""
from __future__ import annotations

import logging
from dataclasses import dataclass

import jwt

log = logging.getLogger(__name__)

REVOKED_PREFIX = "upi:jwt:revoked:"        # written by payment-service on logout


class AuthError(Exception):
    pass


@dataclass(frozen=True)
class Principal:
    username: str
    role: str
    vpa: str | None
    token: str
    jti: str | None = None

    @property
    def is_admin(self) -> bool:
        return self.role == "ADMIN"


def verify(token: str, secret: str, issuer: str, redis=None) -> Principal:
    try:
        claims = jwt.decode(token, secret.encode(), algorithms=["HS256"], issuer=issuer,
                            options={"require": ["exp", "sub", "iss"]})
    except jwt.ExpiredSignatureError as e:
        raise AuthError("token expired") from e
    except jwt.PyJWTError as e:
        raise AuthError("invalid token") from e

    jti = claims.get("jti")
    if jti and redis is not None:
        try:
            if redis.exists(REVOKED_PREFIX + jti):
                raise AuthError("token revoked")
        except AuthError:
            raise
        except Exception as e:  # Redis down: the bank still checks revocation on every call
            log.warning("Revocation check skipped, Redis unavailable: %s", e)

    return Principal(username=claims["sub"], role=claims.get("role", "USER"),
                     vpa=claims.get("vpa"), token=token, jti=jti)


def bearer(header: str | None) -> str:
    if not header or not header.startswith("Bearer "):
        raise AuthError("missing bearer token")
    return header[len("Bearer "):].strip()
