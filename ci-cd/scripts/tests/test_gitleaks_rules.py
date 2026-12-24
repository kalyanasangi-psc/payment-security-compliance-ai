"""Self-test of ci-cd/gitleaks.toml: generated private keys are found, public keys are not.

Keys are generated in a temporary directory; no sample is ever committed. GITLEAKS names the binary.
"""

import base64
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from cryptography.hazmat.primitives.asymmetric import ec, ed25519
from cryptography.hazmat.primitives.serialization import Encoding, NoEncryption, PrivateFormat, PublicFormat

CONFIG = Path(__file__).resolve().parents[2] / "gitleaks.toml"
P256_OIDS = bytes.fromhex("301306072a8648ce3d020106082a8648ce3d030107")


def der(tag: int, body: bytes) -> bytes:
    size = bytes([len(body)]) if len(body) < 128 else bytes([0x81, len(body)])
    return bytes([tag]) + size + body


def samples() -> tuple[dict[str, bytes], dict[str, bytes]]:
    key = ec.generate_private_key(ec.SECP256R1())
    ed = ed25519.Ed25519PrivateKey.generate()
    secret = der(4, key.private_numbers().private_value.to_bytes(32))
    short = der(0x30, der(2, b"\1") + secret)  # RFC 5915 without parameters or public key

    def pkcs8(version: int, inner: bytes, tail: bytes = b"") -> bytes:
        return der(0x30, der(2, bytes([version])) + P256_OIDS + der(4, inner) + tail)

    point = key.public_key().public_bytes(Encoding.X962, PublicFormat.UncompressedPoint)
    private = {
        "p256-pkcs8": key.private_bytes(Encoding.DER, PrivateFormat.PKCS8, NoEncryption()),
        "p256-pkcs8-jdk": pkcs8(0, short),
        "p256-pkcs8-v2": pkcs8(1, short, der(0x81, b"\0" + point)),
        "p256-sec1": key.private_bytes(Encoding.DER, PrivateFormat.TraditionalOpenSSL, NoEncryption()),
        "p256-sec1-short": short,
        "ed25519-pkcs8": ed.private_bytes(Encoding.DER, PrivateFormat.PKCS8, NoEncryption()),
    }
    public = {
        "p256-public": key.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo),
        "ed25519-public": ed.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo),
    }
    return private, public


class GitleaksRules(unittest.TestCase):
    def test_private_keys_are_found_and_public_keys_are_not(self) -> None:
        private, public = samples()
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "src"
            source.mkdir()
            for name, value in {**private, **public}.items():
                (source / f"{name}.txt").write_text(f"value: {base64.b64encode(value).decode()}\n")
            report = Path(tmp) / "report.json"
            subprocess.run(  # noqa: S603 - fixed argv
                [os.environ.get("GITLEAKS", "gitleaks"), "dir", "--config", str(CONFIG), "--redact", "--no-banner",
                 "--exit-code", "0", "--report-format", "json", "--report-path", str(report), str(source)],
                check=True, capture_output=True,
            )  # fmt: skip
            found = {Path(leak["File"]).stem: leak["RuleID"] for leak in json.loads(report.read_text())}
        self.assertEqual(set(found), set(private))
        for name, rule in found.items():
            self.assertTrue(rule.startswith(name.split("-")[0]), (name, rule))


if __name__ == "__main__":
    unittest.main()
