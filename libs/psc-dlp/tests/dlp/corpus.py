"""Seeded synthetic DLP corpus, generated at test time from a fixed seed.

Nothing secret-looking is committed: card numbers use test issuer ranges only, keys and tokens are
random bytes, and every document is built in memory. Each positive document carries one seeded
prohibited item in a carrier format, sometimes with an evasion; negatives are realistic clean text.
"""

from __future__ import annotations

import base64
import json
import random
import string
from collections.abc import Callable, Iterator
from dataclasses import dataclass

SEED = 20261207

# Issuer prefixes used only for test cards, with the lengths each network issues.
_TEST_IINS: tuple[tuple[str, tuple[int, ...]], ...] = (
    ("411111", (16,)),
    ("400000", (13, 16, 19)),
    ("555555", (16,)),
    ("510510", (16,)),
    ("222300", (16,)),
    ("378282", (15,)),
    ("601100", (16,)),
    ("353011", (16,)),
    ("620000", (16, 19)),
)
_FULLWIDTH = str.maketrans("0123456789", "０１２３４５６７８９")
_ARABIC_INDIC = str.maketrans("0123456789", "٠١٢٣٤٥٦٧٨٩")


@dataclass(frozen=True)
class Doc:
    category: str
    kind: str
    text: str | None
    structured: object
    secrets: tuple[str, ...]


def luhn_digit(body: str) -> str:
    total = 0
    for i, ch in enumerate(reversed(body)):
        d = int(ch)
        if i % 2 == 0:
            d *= 2
            if d > 9:
                d -= 9
        total += d
    return str((10 - total % 10) % 10)


class Gen:
    def __init__(self, seed: int = SEED) -> None:
        self.r = random.Random(seed)  # noqa: S311 - deterministic synthetic test data

    def digits(self, n: int) -> str:
        return "".join(self.r.choice(string.digits) for _ in range(n))

    def hex(self, n: int, upper: bool = True) -> str:
        value = "".join(self.r.choice("0123456789abcdef") for _ in range(n))
        return value.upper() if upper else value

    def b64url(self, raw: bytes) -> str:
        return base64.urlsafe_b64encode(raw).decode().rstrip("=")

    def word(self, n: int) -> str:
        return "".join(self.r.choice(string.ascii_letters + string.digits) for _ in range(n))

    def pan(self) -> str:
        prefix, lengths = self.r.choice(_TEST_IINS)
        length = self.r.choice(lengths)
        body = prefix + self.digits(length - len(prefix) - 1)
        return body + luhn_digit(body)

    def bad_luhn(self, length: int = 16) -> str:
        body = self.r.choice("23456") + self.digits(length - 2)
        good = luhn_digit(body)
        return body + str((int(good) + 1 + self.r.randrange(9)) % 10)


def _grouped(pan: str, sep: str) -> str:
    if len(pan) == 15:
        return sep.join((pan[:4], pan[4:10], pan[10:]))
    return sep.join(pan[i : i + 4] for i in range(0, len(pan), 4))


def pan_forms(g: Gen, pan: str) -> list[tuple[str, str]]:
    """(display form, evasion name). The display form is what appears in the document."""
    return [
        (pan, "plain"),
        (_grouped(pan, " "), "spaces"),
        (_grouped(pan, "-"), "dashes"),
        (_grouped(pan, "."), "dots"),
        (pan.translate(_FULLWIDTH), "fullwidth"),
        (pan.translate(_ARABIC_INDIC), "arabic-indic"),
        ("​".join(_grouped(pan, " ").split(" ")), "zero-width"),
        (_grouped(pan, " ").replace(" ", "\n", 1), "line-break"),
        (_grouped(pan, "  "), "double-space"),
    ]


def _carriers(item: str) -> list[tuple[str, str]]:
    return [
        ("text", f"Customer called about the card {item} and asked for a refund."),
        ("log", f"2026-12-07T10:15:02.114Z INFO  payment-svc req=7f3a value={item} status=ok"),
        ("csv", f"id,name,value,amount\n17,A. Customer,{item},10.00\n"),
        ("xml", f"<record><id>17</id><value>{item}</value></record>"),
        ("email", f"From: ops@example.test\nSubject: issue\n\nPlease check {item} today.\n"),
    ]


def _pans(g: Gen) -> Iterator[Doc]:
    for _ in range(12):
        pan = g.pan()
        for form, evasion in pan_forms(g, pan):
            for kind, text in _carriers(form)[: 2 if evasion != "plain" else 5]:
                yield Doc("pan", f"{kind}/{evasion}", text, None, (pan, form))
    for _ in range(10):
        pan = g.pan()
        yield Doc("pan", "json", None, {"customer": "A", "card": {"number": pan}}, (pan,))
        yield Doc("pan", "csv-rows", None, [["id", "pan"], ["1", _grouped(pan, " ")]], (pan,))


def _track(g: Gen) -> Iterator[Doc]:
    for _ in range(15):
        pan = g.pan()
        expiry = f"{g.r.randint(26, 33)}{g.r.randint(1, 12):02d}"
        track2 = f";{pan}={expiry}{g.digits(3)}{g.digits(g.r.randint(8, 16))}?"
        track2d = f"{pan}D{expiry}{g.digits(3)}{g.digits(10)}"
        track1 = f"%B{pan}^DOE/JOHN A^{expiry}{g.digits(3)}{g.digits(14)}?"
        for item in (track2, track2d, track1):
            for kind, text in _carriers(item)[:3]:
                yield Doc("track_data", kind, text, None, (pan,))


def _cvv(g: Gen) -> Iterator[Doc]:
    labels = ("CVV", "cvv2", "CVC", "cvc2", "CSC", "Card Verification Value", "security code", "CID")
    for label in labels:
        for _ in range(4):
            cvv = g.digits(g.r.choice((3, 4)))
            for sep in (": ", "=", " "):
                yield Doc(
                    "cvv", "text", f"Card details given by phone, {label}{sep}{cvv}, exp 12/28.", None, (cvv,)
                )
        cvv = g.digits(3)
        yield Doc("cvv", "json", None, {"payment": {"cvv": cvv}}, (cvv,))


def _pin(g: Gen) -> Iterator[Doc]:
    for _ in range(12):
        pin = g.digits(g.r.choice((4, 5, 6)))
        yield Doc("pin", "text", f"Customer PIN: {pin} was reset by the agent.", None, (pin,))
        yield Doc("pin", "ini", f"[terminal]\npin={pin}\n", None, (pin,))
        yield Doc("pin", "json", None, {"pin": pin}, (pin,))
    for label in ("PIN block", "pinblock", "EPB", "encrypted_pin", "pin_data"):
        for _ in range(5):
            block = g.hex(16, upper=g.r.random() < 0.5)
            yield Doc("pin_block", "log", f"2026-12-07 DEBUG hsm {label}={block} zone=1", None, (block,))
            yield Doc("pin_block", "json", None, {label: block}, (block,))


def _keys(g: Gen) -> Iterator[Doc]:
    kinds = (
        "RSA PRIVATE KEY",
        "EC PRIVATE KEY",
        "PRIVATE KEY",
        "OPENSSH PRIVATE KEY",
        "ENCRYPTED PRIVATE KEY",
    )
    for kind in kinds:
        for _ in range(4):
            body = base64.b64encode(g.r.randbytes(g.r.randint(120, 600))).decode()
            lines = "\n".join(body[i : i + 64] for i in range(0, len(body), 64))
            pem = f"-----BEGIN {kind}-----\n{lines}\n-----END {kind}-----"
            yield Doc("private_key", "pem", f"config:\n  tls_key: |\n{pem}\n", None, (body[:40],))
    for _ in range(8):
        d = g.b64url(g.r.randbytes(32))
        jwk = {
            "kty": "EC",
            "crv": "P-256",
            "x": g.b64url(g.r.randbytes(32)),
            "y": g.b64url(g.r.randbytes(32)),
            "d": d,
        }
        yield Doc("private_key", "jwk-text", json.dumps(jwk), None, (d,))
    for label in ("ZPK", "zmk", "BDK", "kek", "aes_key", "secret_key", "key_value", "TMK"):
        for length in (32, 48, 64):
            key = g.hex(length, upper=g.r.random() < 0.5)
            yield Doc("secret_key", "text", f"Loaded {label}: {key} into the HSM.", None, (key,))


def _cloud_and_tokens(g: Gen) -> Iterator[Doc]:
    for _ in range(12):
        key_id = g.r.choice(("AKIA", "ASIA")) + "".join(
            g.r.choice(string.ascii_uppercase + string.digits) for _ in range(16)
        )
        secret = "".join(g.r.choice(string.ascii_letters + string.digits + "/+") for _ in range(40))
        yield Doc("cloud_credential", "ini", f"[default]\naws_access_key_id = {key_id}\n", None, (key_id,))
        yield Doc(
            "cloud_credential", "ini", f"[default]\naws_secret_access_key = {secret}\n", None, (secret,)
        )
        yield Doc("cloud_credential", "env", f"export AWS_SECRET_ACCESS_KEY={secret}", None, (secret,))
    for _ in range(12):
        header = g.b64url(json.dumps({"alg": g.r.choice(("HS256", "RS256", "ES256")), "typ": "JWT"}).encode())
        payload = g.b64url(json.dumps({"sub": g.word(8), "exp": g.r.randint(1, 2**31)}).encode())
        token = f"{header}.{payload}.{g.b64url(g.r.randbytes(32))}"
        yield Doc("token", "http", f"GET /api HTTP/1.1\nAuthorization: Bearer {token}\n", None, (token,))
        yield Doc("token", "text", f"The session token was {token} according to the logs.", None, (token,))
    for label in (
        "Bearer",
        "access_token",
        "refresh_token",
        "api_key",
        "x-api-key",
        "client_secret",
        "auth_token",
    ):
        for _ in range(4):
            value = g.word(g.r.randint(20, 48))
            sep = " " if label == "Bearer" else g.r.choice((": ", "=", '": "'))
            yield Doc(
                "token",
                "text",
                f'{{"{label}{sep}{value}"}}' if sep == '": "' else f"{label}{sep}{value}",
                None,
                (value,),
            )


def _passwords(g: Gen) -> Iterator[Doc]:
    for label in ("password", "Password", "PASSWD", "pwd", "passphrase", "secret"):
        for _ in range(4):
            value = g.word(g.r.randint(8, 20)) + g.r.choice("!@#$%^&*")
            yield Doc("password", "ini", f"[db]\nuser=app\n{label}={value}\n", None, (value,))
            yield Doc(
                "password", "yaml", f"datasource:\n  username: app\n  {label}: {value}\n", None, (value,)
            )
            yield Doc(
                "password",
                "xml",
                f"<db><user>app</user><{label.lower()}>{value}</{label.lower()}></db>",
                None,
                (value,),
            )
            yield Doc("password", "json", None, {"db": {"user": "app", label: value}}, (value,))
    for label in ("signing_key", "hmac_secret", "token_value", "salt", "private_token"):
        for _ in range(4):
            value = g.word(32)
            yield Doc("secret", "yaml", f"app:\n  {label}: {value}\n", None, (value,))


def _payloads(g: Gen) -> Iterator[Doc]:
    for _ in range(20):
        pan = g.pan()
        secondary = g.r.random() < 0.3
        first = g.r.choice("4567") if not secondary else g.r.choice("CDEF")
        bitmap = first + g.hex(15) + (g.hex(16) if secondary else "")
        message = f"{g.r.choice(('0100', '0200', '0420', '1100'))}{bitmap}{len(pan):02d}{pan}{g.digits(30)}"
        yield Doc("iso8583", "log", f"2026-12-07 TRACE switch raw={message}", None, (pan,))
    for _ in range(20):
        pan = g.pan()
        bcd = pan + ("F" if len(pan) % 2 else "")
        tlv = f"5A{len(bcd) // 2:02X}{bcd}5F2403{g.digits(6)}9F2608{g.hex(16)}"
        track = f"{pan}D{g.digits(4)}{g.digits(3)}{g.digits(8)}"
        track = track + ("F" if len(track) % 2 else "")
        tlv += f"57{len(track) // 2:02X}{track}"
        if g.r.random() < 0.4:
            tlv = f"70{len(tlv) // 2:02X}{tlv}"
        if g.r.random() < 0.5:
            tlv = " ".join(tlv[i : i + 2] for i in range(0, len(tlv), 2))
        if g.r.random() < 0.3:
            tlv = tlv.lower()
        yield Doc("emv_tlv", "log", f"kernel trace: {tlv}", None, (pan,))


def _evasions(g: Gen) -> Iterator[Doc]:
    """Forms named by the 1.5a security review: neighbouring numbers, identifier-style keys,
    other separators, encodings, invisible characters, structured context and vendor formats."""
    for _ in range(6):
        pan = g.pan()
        spaced = _grouped(pan, " ")
        for text in (
            f"Order 2024 {spaced} shipped",
            f"Ref {g.digits(9)} {_grouped(pan, '-')} ok",
            f"{g.digits(2)} {spaced} {g.digits(2)}",
            f"card {_grouped(pan, '/')} end",
            f"card {_grouped(pan, '_')} end",
            f"card {_grouped(pan, '|')} end",
            f"card {_grouped(pan, chr(0x2013))} end",
            f"card {_grouped(pan, '    ')} end",
            f"card {chr(0x200E).join(spaced.split(' '))} end",
            f"card {chr(0x202E).join(spaced.split(' '))} end",
        ):
            yield Doc("pan", "evasion", text, None, (pan,))
        yield Doc("pan", "plus", f"card={_grouped(pan, '+')}&x=1", None, (pan,))
        yield Doc("pan", "line-separator", f"card {chr(0x2028).join(spaced.split(' '))}", None, (pan,))
        double = "%2520".join(spaced.split(" "))
        yield Doc("pan", "double-encoded", f"GET /pay?card={double}", None, (pan, double))
        other = g.pan()
        yield Doc("pan", "two-cards", f"cards: {pan} {other}", None, (pan, other))
        encoded = "%20".join(spaced.split(" "))
        yield Doc("pan", "url-encoded", f"GET /pay?card={encoded}&x=1", None, (pan, encoded))
        entities = "".join(f"&#{ord(c)};" for c in pan)
        yield Doc("pan", "html-entities", f"<td>{entities}</td>", None, (pan, entities))
    for _ in range(3):
        password = g.word(12) + "!"
        cvv, pin = g.digits(3), g.digits(4)
        key = g.hex(32)
        yield Doc("password", "env", f"DB_PASSWORD={password}", None, (password,))
        yield Doc("password", "camel", f'{{"userPassword": "{password}"}}', None, (password,))
        yield Doc("password", "ini", f"ADMIN_PASS={password}", None, (password,))
        quoted = f"my {g.word(5)}, {g.word(6)}"
        yield Doc("password", "quoted", f'password: "{quoted}"', None, (quoted,))
        yield Doc("cvv", "snake", f"card_cvv: {cvv}", None, (cvv,))
        yield Doc("cvv", "suffix", f"cvv_code={cvv}", None, (cvv,))
        yield Doc("pin", "snake", f"user_pin={pin}", None, (pin,))
        yield Doc("pin", "camel", f"newPin: {pin}", None, (pin,))
        yield Doc("secret_key", "suffix", f"zmk_value: {key}", None, (key,))
        yield Doc("cvv", "nested-json", None, {"card": {"cvv": {"value": cvv}}}, (cvv,))
        yield Doc("password", "csv-header", None, [["user", "password"], ["ann", password]], (password,))
        yield Doc("cvv", "csv-header", None, [["name", "cvv"], ["ann", cvv]], (cvv,))
        yield Doc("cvv", "csv-header-spaced", None, [["Name", "CVV Code"], ["ann", cvv]], (cvv,))
        yield Doc(
            "password",
            "header-parenthesis",
            None,
            [["user", "Password (temp)"], ["a", password]],
            (password,),
        )
        yield Doc("password", "camel-suffix", f"passwordValue={password}", None, (password,))
        yield Doc("cvv", "camel-suffix", f"cvvCode: {cvv}", None, (cvv,))
        yield Doc("pin", "camel-suffix", f"pinValue={pin}", None, (pin,))
        yield Doc(
            "password", "long-suffix", f"db_password_for_reporting_service={password}", None, (password,)
        )
        yield Doc(
            "password",
            "long-dotted-key",
            f"spring.security.oauth2.client.registration.cognito.client-secret={password}",
            None,
            (password,),
        )
        deep = {"datasource": {"primary": {"connection": {"properties": {"password": password}}}}}
        yield Doc("password", "deep-nested", None, deep, (password,))
        yield Doc("pin", "account", f"account_pin: {pin}", None, (pin,))
        yield Doc("pin", "terminal", f"terminal_pin={pin}", None, (pin,))
        yield Doc("pin", "admin-camel", f"adminPin: {pin}", None, (pin,))
        yield Doc("pin", "nested-account", None, {"account": {"pin": pin}}, (pin,))
        yield Doc("secret_key", "android", f"android_keystore_aes_key: {key}", None, (key,))
        yield Doc("secret_key", "valid", f"valid_zmk={key}", None, (key,))
    for _ in range(4):
        secret = g.word(14)
        yield Doc("password", "url", f"jdbc:postgresql://app:{secret}@db.internal:5432/psc", None, (secret,))
        basic = base64.b64encode(f"app:{g.word(16)}".encode()).decode()
        yield Doc("token", "basic-auth", f"Authorization: Basic {basic}", None, (basic,))
        for token in (
            "gh" + "p_" + g.word(36),
            "github" + "_pat_" + g.word(40),
            "xo" + "xb-" + g.digits(12) + "-" + g.word(24),
            "sk" + "_live_" + g.word(24),
            "gl" + "pat-" + g.word(20),
        ):
            yield Doc("token", "vendor", f"export TOKEN_VALUE={token}", None, (token,))
        account_key = base64.b64encode(g.r.randbytes(64)).decode()
        yield Doc(
            "cloud_credential",
            "azure",
            f"DefaultEndpointsProtocol=https;AccountName=x;AccountKey={account_key};EndpointSuffix=core",
            None,
            (account_key,),
        )
        der = bytes.fromhex("308204bd020100300d06092a864886f70d0101010500") + g.r.randbytes(200)
        body = base64.b64encode(der).decode()
        yield Doc("private_key", "headerless", f"key material:\n{body}\n", None, (body[24:64],))
        pan = g.pan()
        bcd = pan + ("F" if len(pan) % 2 else "")
        padded = f"0000{g.hex(6)}5A{len(bcd) // 2:02X}{bcd}{g.hex(8)}"
        yield Doc("emv_tlv", "padded", f"apdu {padded}", None, (pan,))
        shifted = f"A{g.hex(10)}5A{len(bcd) // 2:02X}{bcd}{g.hex(6)}"
        yield Doc("emv_tlv", "half-byte-shift", f"trace {shifted}", None, (pan,))
        long_dump = "00" * 5000 + f"5A{len(bcd) // 2:02X}{bcd}" + "00" * 10
        yield Doc("emv_tlv", "long-dump", f"memory {long_dump}", None, (pan,))


GENERATORS: tuple[Callable[[Gen], Iterator[Doc]], ...] = (
    _pans,
    _track,
    _cvv,
    _pin,
    _keys,
    _cloud_and_tokens,
    _passwords,
    _payloads,
    _evasions,
)


def positives(seed: int = SEED) -> list[Doc]:
    g = Gen(seed)
    return [doc for generate in GENERATORS for doc in generate(g)]


def negatives(seed: int = SEED + 1) -> list[str]:
    """Realistic clean documents: identifiers, numbers and encodings that resemble the above."""
    g = Gen(seed)
    out: list[str] = []
    for _ in range(60):
        out.append(
            f"Invoice INV-2026-{g.digits(6)} for order {g.bad_luhn(16)} "
            f"totals EUR {g.r.randint(1, 99999)}.{g.digits(2)}"
        )
        out.append(
            f"request_id={g.r.getrandbits(128):032x} trace={g.hex(16, upper=False)} "
            f"took {g.r.randint(1, 900)} ms"
        )
        uuid = f"{g.hex(8, False)}-{g.hex(4, False)}-{g.hex(4, False)}-{g.hex(4, False)}-{g.hex(12, False)}"
        out.append(
            f"Assessment {uuid} moved to scoping at "
            f"2026-12-{g.r.randint(1, 28):02d}T{g.r.randint(0, 23):02d}:00:00Z"
        )
        out.append(f"commit {g.hex(40, False)} merged; sha256 {g.hex(64, False)}")
        out.append(
            f"Call +44 20 {g.digits(4)} {g.digits(4)} or "
            f"+1 ({g.digits(3)}) {g.digits(3)}-{g.digits(4)} for support."
        )
        out.append(
            f"IBAN GB{g.digits(2)} WEST {g.digits(4)} {g.digits(4)} {g.digits(4)} {g.digits(2)}, "
            f"ref {g.digits(10)}"
        )
        out.append(f"logo: data:image/png;base64,{base64.b64encode(g.r.randbytes(90)).decode()}")
        out.append(
            f"Version 4.{g.r.randint(0, 20)}.{g.r.randint(0, 99)} deployed to "
            f"10.{g.r.randint(0, 255)}.{g.r.randint(0, 255)}.{g.r.randint(1, 254)}"
        )
        out.append(
            f"Totals: 1,{g.digits(3)},{g.digits(3)}.{g.digits(2)}; rows {g.digits(5)}; batch {g.digits(8)}"
        )
        out.append("The password policy requires 14 characters and the PIN pad was replaced in the branch.")
        out.append(f"cache_key={g.hex(32, False)} public_key_fingerprint: {g.hex(64, False)}")
        out.append(f"key_id: {g.hex(32)} pin_retry_timeout_ms: {g.r.randint(1000, 60000)} pin_length=4")
    return out
