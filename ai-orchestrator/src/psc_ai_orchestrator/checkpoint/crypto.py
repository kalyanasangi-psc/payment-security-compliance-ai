"""Per-tenant data keys and AES-256-GCM for checkpoint blobs (ADR-0003 §5).

Each tenant has a 256-bit data key, stored only wrapped by the key-encryption key (KEK) with the
tenant id as associated data. Every blob is ``0x01 | nonce(12) | ciphertext+tag`` with associated
data ``tenant | thread | place`` (the checkpoint id, or checkpoint, task, index and channel of a
write), so a blob copied to another tenant, thread, checkpoint or write fails to decrypt. Deleting a
tenant's wrapped key crypto-shreds its checkpoints. The KEK is a local key in 1.6b; KMS (tenant CMK,
encryption context tenant + thread) replaces it in 1.7.
"""

from __future__ import annotations

import base64
import os
import threading
from collections.abc import Callable
from pathlib import Path

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

_VERSION = b"\x01"
_NONCE = 12


class CryptoError(Exception):
    """Decryption or key unwrapping failed (wrong tenant, thread or key, or tampering)."""


class LocalKek:
    """A local 256-bit key-encryption key (base64 in a file readable only by the service)."""

    def __init__(self, key: bytes) -> None:
        if len(key) != 32:
            raise ValueError("the KEK must be 32 bytes")
        self._aead = AESGCM(key)

    @classmethod
    def from_file(cls, path: Path) -> LocalKek:
        return cls(base64.b64decode(path.read_text(encoding="ascii").strip(), validate=True))

    @staticmethod
    def generate() -> bytes:
        return AESGCM.generate_key(bit_length=256)

    def wrap(self, tenant_id: str, data_key: bytes) -> bytes:
        nonce = os.urandom(_NONCE)
        return _VERSION + nonce + self._aead.encrypt(nonce, data_key, f"psc-dek|{tenant_id}".encode())

    def unwrap(self, tenant_id: str, wrapped: bytes) -> bytes:
        if len(wrapped) < 1 + _NONCE + 16 or wrapped[:1] != _VERSION:
            raise CryptoError("wrapped key malformed")
        try:
            return self._aead.decrypt(
                wrapped[1 : 1 + _NONCE], wrapped[1 + _NONCE :], f"psc-dek|{tenant_id}".encode()
            )
        except InvalidTag:
            raise CryptoError("wrapped key does not unwrap for this tenant") from None

    def __repr__(self) -> str:
        return "LocalKek(<redacted>)"


def _aad(tenant_id: str, thread_id: str, context: str) -> bytes:
    # The blob's place: tenant, thread and, from the saver, checkpoint id (and task, index, channel).
    return f"psc-ckpt|v2|{tenant_id}|{thread_id}|{context}".encode()


class KeyRing:
    """Data keys per tenant, created on first use through ``load``/``store`` callbacks (the saver's
    key table) and cached in memory for the life of the process."""

    def __init__(
        self,
        kek: LocalKek,
        load: Callable[[str], bytes | None],
        store: Callable[[str, bytes], bytes],
    ) -> None:
        self._kek = kek
        self._load = load
        self._store = store
        self._lock = threading.Lock()
        self._keys: dict[str, AESGCM] = {}

    def _key(self, tenant_id: str) -> AESGCM:
        with self._lock:
            cached = self._keys.get(tenant_id)
            if cached is not None:
                return cached
            wrapped = self._load(tenant_id)
            if wrapped is None:
                # store() returns the row that won a concurrent insert.
                wrapped = self._store(
                    tenant_id, self._kek.wrap(tenant_id, AESGCM.generate_key(bit_length=256))
                )
            key = AESGCM(self._kek.unwrap(tenant_id, wrapped))
            self._keys[tenant_id] = key
            return key

    def forget(self, tenant_id: str) -> None:
        with self._lock:
            self._keys.pop(tenant_id, None)

    def encrypt(self, tenant_id: str, thread_id: str, plaintext: bytes, context: str = "") -> bytes:
        nonce = os.urandom(_NONCE)
        return (
            _VERSION
            + nonce
            + self._key(tenant_id).encrypt(nonce, plaintext, _aad(tenant_id, thread_id, context))
        )

    def decrypt(self, tenant_id: str, thread_id: str, blob: bytes, context: str = "") -> bytes:
        if len(blob) < 1 + _NONCE + 16 or blob[:1] != _VERSION:
            raise CryptoError("blob malformed")
        try:
            return self._key(tenant_id).decrypt(
                blob[1 : 1 + _NONCE], blob[1 + _NONCE :], _aad(tenant_id, thread_id, context)
            )
        except InvalidTag:
            raise CryptoError("blob does not decrypt for this tenant and thread") from None
