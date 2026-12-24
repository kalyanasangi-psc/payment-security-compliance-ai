"""OBO token signatures: ES256 with P-256 keys, and nothing else (ADR-0018 amendment 3)."""

from __future__ import annotations

import base64
from typing import Any

import pytest
from cryptography.hazmat.primitives.asymmetric import ec, ed25519, rsa
from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from support.world import build_world

from psc_ai_orchestrator.tokens import OboToken, TokenError, load_verification_keys

N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551  # the order of P-256


def _pem(key: Any) -> bytes:
    return key.public_key().public_bytes(Encoding.PEM, PublicFormat.SubjectPublicKeyInfo)


def _with_signature(token: str, signature: bytes) -> str:
    return token.rsplit(".", 1)[0] + "." + base64.urlsafe_b64encode(signature).rstrip(b"=").decode()


def test_signatures_verify_only_under_core_s_key() -> None:
    world = build_world()
    core = world.core
    run = core.create_run(world.a.version, "validation_gaps", world.a.manager)
    keys = load_verification_keys(_pem(core.key))
    # A short r or s appears about once in 128 signatures and must keep its leading zeros.
    for _ in range(600):
        assert OboToken(core.mint(run)).verify(keys)
    other = load_verification_keys(_pem(ec.generate_private_key(ec.SECP256R1())))
    token = core.mint(run)
    assert not OboToken(token).verify(other)
    assert OboToken(token).verify([*other, *keys])  # during a rotation, any trusted key


def test_other_algorithms_and_degenerate_signatures_are_refused() -> None:
    world = build_world()
    core = world.core
    run = core.create_run(world.a.version, "validation_gaps", world.a.manager)
    keys = load_verification_keys(_pem(core.key))
    for alg in ("EdDSA", "ES384", "HS256", "none", None):
        token = core.sign({"alg": alg, "typ": "obo+jwt", "kid": core.kid}, core.claims_for(run))
        assert not OboToken(token).verify(keys)
    token = core.mint(run)
    raw = base64.urlsafe_b64decode(token.rsplit(".", 1)[1] + "==")
    r, s = int.from_bytes(raw[:32]), int.from_bytes(raw[32:])
    order = N.to_bytes(32)
    for bad in (bytes(64), order + order, raw[:32] + bytes(32), bytes(32) + raw[32:], raw[32:] + raw[:32]):
        assert not OboToken(_with_signature(token, bad)).verify(keys)
    # Another length, DER among them, is not a compact token at all.
    for bad in (raw[:63], raw + b"\0", encode_dss_signature(r, s)):
        with pytest.raises(TokenError):
            OboToken(_with_signature(token, bad))
    # (r, n - s) is valid too: a token is identified by its jti, never by its signature.
    mirrored = OboToken(_with_signature(token, raw[:32] + (N - s).to_bytes(32)))
    assert mirrored.verify(keys)
    assert mirrored.claims == OboToken(token).claims


def test_only_p256_keys_are_loaded() -> None:
    good = _pem(ec.generate_private_key(ec.SECP256R1()))
    foreign = [
        _pem(ec.generate_private_key(ec.SECP384R1())),
        _pem(ec.generate_private_key(ec.SECP256K1())),
        _pem(ed25519.Ed25519PrivateKey.generate()),
        _pem(rsa.generate_private_key(public_exponent=65537, key_size=2048)),
    ]
    der = bytearray(base64.b64decode(b"".join(good.splitlines()[1:-1])))
    der[-1] ^= 1  # not on the curve any more
    foreign.append(
        b"-----BEGIN PUBLIC KEY-----\n" + base64.encodebytes(bytes(der)) + b"-----END PUBLIC KEY-----\n"
    )
    for pem in foreign:
        with pytest.raises(TokenError, match="P-256"):
            load_verification_keys(good + pem)
