"""HTTPS client for Core's internal pipeline intake, with mutual TLS (increment 1.5c).

One client per stage identity: the client certificate's subject is the identity (scanner, parser,
dlp, sweeper) and Core allows each identity only its own operations. The server certificate is verified
against a dedicated CA file and the host name is checked. Wire contract (mirrors
``PipelineIntakeController``):

* ``POST /internal/evidence/uploads/{uploadId}/{received|scanned|parsed|accepted|rejected|failed}``
  with ``Content-Type: application/json``; enums travel in lower case.
* 200 with ``{"stage", "changed", "evidenceId"}``.
* The sweeper: ``POST /internal/evidence/cleanups/claim`` and ``.../uploads/{uploadId}/cleaned``.
* 404 / 409 (and other 4xx) problem+json with a stable ``code``: refused, never retried.
* 408, 425, 429, 5xx, a 4xx without a problem ``code`` (a proxy's), timeouts and connection or
  TLS failures: unavailable (retried by the stage).
* ``parsed`` carries ``intermediateSha256`` (the intermediate object the parser wrote);
  ``accepted`` carries ``originalSha256`` (the original as scanned; Core compares it with the hash
  recorded by ``received``) and ``inputSha256`` (the intermediate bytes the DLP stage read; Core
  compares it with ``intermediateSha256``). See INTERNAL_PIPELINE_CONTRACT.md.

No body carries a tenant, content, a signature name or a file name.
"""

from __future__ import annotations

import http.client
import json
import logging
import ssl
from pathlib import Path
from typing import Any
from uuid import UUID

from psc_evidence.pipeline.ports import (
    Cleaned,
    DueUpload,
    IntakeRefusedError,
    IntakeResult,
    IntakeUnavailableError,
    RejectionStage,
    Verdict,
)

_LOG = logging.getLogger(__name__)
_MAX_RESPONSE = 64 * 1024
_RETRYABLE = frozenset({408, 425, 429})
_CONTENTION = "CONCURRENT_UPDATE"  # a 409 that decides nothing: the contract says retry
_PATH = "/internal/evidence/uploads/{upload}/{operation}"


def client_context(ca_file: Path, cert_file: Path, key_file: Path) -> ssl.SSLContext:
    """TLS 1.2+ client context: server verified against ``ca_file`` only, client certificate set."""
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.verify_mode = ssl.CERT_REQUIRED
    context.check_hostname = True
    context.load_verify_locations(cafile=str(ca_file))
    context.load_cert_chain(certfile=str(cert_file), keyfile=str(key_file))
    return context


def _require_verification(context: ssl.SSLContext) -> None:
    if context.verify_mode is not ssl.CERT_REQUIRED or not context.check_hostname:
        raise ValueError("the intake client requires server verification")


class _CoreClient:
    """Posts JSON to Core's pipeline listener over mutual TLS."""

    def __init__(self, host: str, port: int, context: ssl.SSLContext, *, timeout: float = 30.0) -> None:
        _require_verification(context)
        self._host = host
        self._port = port
        self._context = context
        self._timeout = timeout

    def use(self, context: ssl.SSLContext) -> None:
        """Another context, for example with a renewed certificate."""
        _require_verification(context)
        self._context = context

    def accepts_us(self) -> bool:
        """Whether Core answers this worker's certificate. Connecting proves nothing: in TLS 1.3 a refusal
        comes only with the first answer. Core refuses the empty report after it has checked the
        certificate and before it looks at any upload; it does not audit it."""
        try:
            self._send(_PATH.format(upload=UUID(int=0), operation="failed"), {})
        except IntakeRefusedError as e:
            if e.code == "INVALID_REQUEST":
                return True
            _LOG.warning("core refuses this worker: %s", e.code)
        except IntakeUnavailableError:
            _LOG.warning("core intake unreachable")
        return False

    def _send(self, path: str, body: dict[str, Any]) -> dict[str, Any]:
        """The answer's JSON object; raises as the ports say."""
        payload = json.dumps(body, separators=(",", ":"), allow_nan=False).encode("utf-8")
        connection = http.client.HTTPSConnection(
            self._host, self._port, context=self._context, timeout=self._timeout
        )
        try:
            connection.request(
                "POST",
                path,
                body=payload,
                headers={"Content-Type": "application/json", "Accept": "application/json"},
            )
            response = connection.getresponse()
            data = response.read(_MAX_RESPONSE + 1)
            status = response.status
        except (OSError, http.client.HTTPException) as e:  # includes ssl.SSLError and timeouts
            raise IntakeUnavailableError(f"core intake unreachable ({type(e).__name__})") from None
        finally:
            connection.close()
        return _answer(status, data)


class HttpsCoreIntake(_CoreClient):
    """A ``CoreIntake`` for one stage identity."""

    def received(self, upload_id: UUID, sha256: str, size_bytes: int) -> IntakeResult:
        return self._post(upload_id, "received", {"sha256": sha256, "sizeBytes": size_bytes})

    def scanned(
        self, upload_id: UUID, scanner_version: str, verdict: Verdict, reason: str | None
    ) -> IntakeResult:
        body = {"scannerVersion": scanner_version, "verdict": verdict.value, "reason": reason}
        return self._post(upload_id, "scanned", body)

    def parsed(
        self, upload_id: UUID, parser_version: str, intermediate_sha256: str, original_sha256: str
    ) -> IntakeResult:
        body = {
            "parserVersion": parser_version,
            "intermediateSha256": intermediate_sha256,
            "originalSha256": original_sha256,
        }
        return self._post(upload_id, "parsed", body)

    def accepted(self, upload_id: UUID, cleaned: Cleaned) -> IntakeResult:
        return self._post(upload_id, "accepted", accepted_body(cleaned))

    def rejected(
        self, upload_id: UUID, stage: RejectionStage, reason: str, original_sha256: str | None
    ) -> IntakeResult:
        body = {"stage": stage.value, "reason": reason, "originalSha256": original_sha256}
        return self._post(upload_id, "rejected", body)

    def failed(self, upload_id: UUID, reason: str, *, handover: bool = False) -> IntakeResult:
        return self._post(upload_id, "failed", {"reason": reason, "handover": handover})

    def _post(self, upload_id: UUID, operation: str, body: dict[str, Any]) -> IntakeResult:
        path = _PATH.format(upload=UUID(str(upload_id)), operation=operation)
        return _result(self._send(path, body))


class HttpsCoreCleanups(_CoreClient):
    """``CoreCleanups`` for the sweeper identity."""

    def due(self, limit: int) -> list[DueUpload]:
        uploads = self._send("/internal/evidence/cleanups/claim", {"limit": limit}).get("uploads")
        try:
            if not isinstance(uploads, list):
                raise TypeError
            return [DueUpload(UUID(u["uploadId"]), _text(u["objectKey"])) for u in uploads]
        except (TypeError, KeyError, ValueError, AttributeError):
            raise IntakeUnavailableError("core intake response malformed") from None

    def cleaned(self, upload_id: UUID) -> bool:
        path = _PATH.format(upload=UUID(str(upload_id)), operation="cleaned")
        changed = self._send(path, {}).get("changed")
        if not isinstance(changed, bool):
            raise IntakeUnavailableError("core intake response malformed")
        return changed


def _text(value: object) -> str:
    if not isinstance(value, str):
        raise TypeError
    return value


def accepted_body(cleaned: Cleaned) -> dict[str, Any]:
    return {
        # Left out if there are none, so an older Core takes everything else as before.
        **({"scanReports": list(cleaned.scan_reports)} if cleaned.scan_reports else {}),
        "objectKey": cleaned.object_key,
        "integritySha256": cleaned.integrity_sha256,
        "classification": cleaned.classification,
        "dlpOutcome": cleaned.dlp_outcome.value,
        "rulesetVersion": cleaned.ruleset_version,
        "redactionCount": cleaned.redaction_count,
        "categories": list(cleaned.categories),
        "originalSha256": cleaned.original_sha256,
        "inputSha256": cleaned.input_sha256,
        "transformations": [
            {
                "step": t.step,
                "tool": t.tool,
                "version": t.version,
                "at": t.at.isoformat().replace("+00:00", "Z"),
            }
            for t in cleaned.transformations
        ],
    }


def _answer(status: int, data: bytes) -> dict[str, Any]:
    if len(data) > _MAX_RESPONSE:
        raise IntakeUnavailableError("core intake response too large")
    if status in _RETRYABLE or status >= 500:
        raise IntakeUnavailableError(f"core intake status {status}")
    try:
        body = json.loads(data) if data else {}
    except ValueError:
        body = None
    if status != 200:
        code = body.get("code") if isinstance(body, dict) else None
        if not (isinstance(code, str) and code):
            # Not Core's refusal (Core always sends a problem code): a proxy or gateway answered.
            raise IntakeUnavailableError(f"core intake status {status} without a problem code")
        if code == _CONTENTION:
            raise IntakeUnavailableError("core intake: concurrent update")
        raise IntakeRefusedError(code)
    if not isinstance(body, dict):
        raise IntakeUnavailableError("core intake response malformed")
    return body


def _result(body: dict[str, Any]) -> IntakeResult:
    if not isinstance(body.get("stage"), str):
        raise IntakeUnavailableError("core intake response malformed")
    changed = body.get("changed")
    evidence = body.get("evidenceId")
    try:
        evidence_id = UUID(evidence) if isinstance(evidence, str) else None
    except ValueError:
        raise IntakeUnavailableError("core intake response malformed") from None
    return IntakeResult(body["stage"], changed is True, evidence_id)
