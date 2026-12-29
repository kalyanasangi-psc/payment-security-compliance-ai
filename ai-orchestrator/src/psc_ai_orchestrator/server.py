"""Entry point: ``python -I -m psc_ai_orchestrator.server --config <file.toml>``.

Starts the runtime API on Uvicorn with TLS 1.3. The server requires a client certificate that the
internal CA issued *directly* and whose subject is exactly Core's (``tls.core_client_subject``); any
other peer is disconnected right after the handshake, before HTTP is read. When the listener is up,
one line is printed to stdout (and written to ``listen.ready_file`` if set)::

    PSC_AI_READY {"port": <port>, "clientCertificateThumbprint": "<x5t#S256 of core.client_cert>"}

External tracing SDKs are switched off before LangChain is imported (ADR-0013 rev 3).
"""

from __future__ import annotations

from psc_ai_orchestrator.telemetry import disable_tracing

# Before any LangChain/LangGraph import: no LangSmith variables, tracing off (ADR-0013 rev 3).
disable_tracing()

import argparse  # noqa: E402
import asyncio  # noqa: E402
import contextlib  # noqa: E402
import json  # noqa: E402
import logging  # noqa: E402
import re  # noqa: E402
import socket  # noqa: E402
import ssl  # noqa: E402
import sys  # noqa: E402
import threading  # noqa: E402
from collections.abc import AsyncIterator, Callable  # noqa: E402
from dataclasses import dataclass  # noqa: E402
from pathlib import Path  # noqa: E402
from typing import Any  # noqa: E402

import pg8000.native  # noqa: E402
import uvicorn  # noqa: E402
from cryptography import x509  # noqa: E402
from cryptography.exceptions import InvalidSignature  # noqa: E402
from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa  # noqa: E402
from starlette.applications import Starlette  # noqa: E402
from uvicorn.protocols.http.h11_impl import H11Protocol  # noqa: E402

from psc_ai_orchestrator.checkpoint.crypto import LocalKek  # noqa: E402
from psc_ai_orchestrator.checkpoint.memory import MemoryCheckpointSaver  # noqa: E402
from psc_ai_orchestrator.checkpoint.saver import Pool, PostgresCheckpointSaver  # noqa: E402
from psc_ai_orchestrator.core.client import CoreToolClient  # noqa: E402
from psc_ai_orchestrator.core.transport import HttpsTransport, client_context, thumbprint  # noqa: E402
from psc_ai_orchestrator.gateway.adapters.anthropic_api import AnthropicApi  # noqa: E402
from psc_ai_orchestrator.gateway.adapters.fake import FakeLlm  # noqa: E402
from psc_ai_orchestrator.gateway.audit import TraceSink  # noqa: E402
from psc_ai_orchestrator.gateway.budget import BudgetLedger, Budgets  # noqa: E402
from psc_ai_orchestrator.gateway.gateway import Gateway  # noqa: E402
from psc_ai_orchestrator.gateway.prompts import PromptRegistry  # noqa: E402
from psc_ai_orchestrator.gateway.spend import SpendFile, SpendFileError  # noqa: E402
from psc_ai_orchestrator.graphs.common import Limits  # noqa: E402
from psc_ai_orchestrator.runtime import config as config_module  # noqa: E402
from psc_ai_orchestrator.runtime.api import build_app  # noqa: E402
from psc_ai_orchestrator.runtime.runs import RunManager  # noqa: E402
from psc_ai_orchestrator.tokens import TokenError, TokenStore, load_verification_keys  # noqa: E402

_LOG = logging.getLogger("psc_ai_orchestrator")
_JWS = re.compile(r"[A-Za-z0-9_-]{2,}\.[A-Za-z0-9_-]{2,}\.[A-Za-z0-9_-]{40,}")


class RedactingFormatter(logging.Formatter):
    """Last line of defence: anything shaped like a compact JWS is removed from log lines."""

    def format(self, record: logging.LogRecord) -> str:
        return _JWS.sub("<redacted-token>", super().format(record))


def configure_logging(level: int = logging.INFO, stream: Any = None) -> logging.Handler:
    handler = logging.StreamHandler(stream or sys.stderr)
    handler.setFormatter(RedactingFormatter("%(asctime)s %(levelname)s %(name)s %(message)s"))
    root = logging.getLogger()
    root.handlers[:] = [handler]
    root.setLevel(level)
    return handler


# ---------- Peer policy ----------


@dataclass(frozen=True, slots=True)
class PeerPolicy:
    """Core only: a leaf issued directly by the internal CA with exactly Core's subject and the
    ``clientAuth`` extended key usage."""

    ca: x509.Certificate
    subject: x509.Name

    @classmethod
    def from_files(cls, ca_file: Path, subject: str) -> PeerPolicy:
        return cls(
            x509.load_pem_x509_certificate(ca_file.read_bytes()), x509.Name.from_rfc4514_string(subject)
        )

    def problem(self, der: bytes | None) -> str | None:
        if not der:
            return "no_client_certificate"
        try:
            leaf = x509.load_der_x509_certificate(der)
        except ValueError:
            return "unreadable_certificate"
        if leaf.issuer != self.ca.subject:
            return "issuer_not_internal_ca"
        key = self.ca.public_key()
        algorithm = leaf.signature_hash_algorithm
        if algorithm is None:
            return "unsupported_signature"
        try:
            if isinstance(key, ec.EllipticCurvePublicKey):
                key.verify(leaf.signature, leaf.tbs_certificate_bytes, ec.ECDSA(algorithm))
            elif isinstance(key, rsa.RSAPublicKey):
                key.verify(leaf.signature, leaf.tbs_certificate_bytes, padding.PKCS1v15(), algorithm)
            else:
                return "unsupported_ca_key"
        except InvalidSignature:
            return "not_issued_by_internal_ca"
        if leaf.subject != self.subject:
            return "unknown_subject"
        try:
            usage = leaf.extensions.get_extension_for_class(x509.ExtendedKeyUsage).value
        except x509.ExtensionNotFound:
            return "no_client_auth_usage"
        if x509.oid.ExtendedKeyUsageOID.CLIENT_AUTH not in usage:
            return "no_client_auth_usage"
        return None


def protocol_for(policy: PeerPolicy) -> type[H11Protocol]:
    class CoreOnlyProtocol(H11Protocol):
        def connection_made(self, transport: asyncio.Transport) -> None:  # type: ignore[override]
            super().connection_made(transport)
            ssl_object = transport.get_extra_info("ssl_object")
            der = ssl_object.getpeercert(binary_form=True) if ssl_object is not None else None
            reason = policy.problem(der)
            if reason is not None:
                _LOG.warning("runtime API connection refused: %s", reason)
                transport.abort()

    return CoreOnlyProtocol


def server_context(tls: config_module.Tls) -> ssl.SSLContext:
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_3
    context.verify_mode = ssl.CERT_REQUIRED
    context.load_cert_chain(certfile=str(tls.server_cert), keyfile=str(tls.server_key))
    context.load_verify_locations(cafile=str(tls.ca))
    return context


# ---------- Assembly ----------


@dataclass
class Service:
    app: Starlette
    manager: RunManager
    tokens: TokenStore
    trace: TraceSink
    purge: Callable[[], int]
    close: Callable[[], None]


def build_service(cfg: config_module.Config, *, adapter: Any = None, audit: Any = None) -> Service:
    relaxed = cfg.profile in ("local", "test")
    # Defence in depth: refused here even if the configuration was not loaded through config.load().
    config_module.validate(cfg)
    if not relaxed and (adapter is None or isinstance(adapter, FakeLlm | AnthropicApi)):
        raise config_module.ConfigError(
            "no approved model adapter outside the local and test profiles (B-03)"
        )
    tokens = TokenStore()

    def guard(thread_id: str, plaintext: bytes) -> bool:
        token = tokens.get(thread_id)
        return token is None or not token.contains_in(plaintext.decode("utf-8", "ignore"))

    closers: list[Callable[[], None]] = []
    if cfg.checkpoints.mode == "memory":
        memory = MemoryCheckpointSaver(plaintext_guard=guard)
        saver: Any = memory
        checkpointer: Any = memory
    else:
        cp = cfg.checkpoints
        password = cp.password_file.read_text(encoding="utf-8").strip() if cp.password_file else ""
        ssl_context = ssl.create_default_context() if cp.ssl else None

        def connect() -> pg8000.native.Connection:
            return pg8000.native.Connection(
                cp.user,
                host=cp.host,
                port=cp.port,
                database=cp.database,
                password=password,
                ssl_context=ssl_context,
                timeout=30,
            )

        pool = Pool(connect, cp.pool_size)
        closers.append(pool.close)
        if cp.kek_file is None and not relaxed:
            raise config_module.ConfigError("a generated KEK is allowed only in the local and test profiles")
        kek = LocalKek.from_file(cp.kek_file) if cp.kek_file else LocalKek(LocalKek.generate())
        postgres = PostgresCheckpointSaver(pool, kek, plaintext_guard=guard)
        saver = postgres
        checkpointer = postgres
    transport = HttpsTransport(
        cfg.core.host,
        cfg.core.port,
        client_context(cfg.tls.ca, cfg.core.client_cert, cfg.core.client_key),
        timeout=cfg.core.timeout_seconds,
    )
    keys = None
    if cfg.core.obo_public_key:
        try:
            keys = load_verification_keys(cfg.core.obo_public_key.read_bytes())
        except (OSError, TokenError) as e:
            raise config_module.ConfigError(f"core.obo_public_key: {e}") from e
    tools = CoreToolClient(transport, tokens, verification_keys=keys)
    spend = None
    if cfg.model.spend_file is not None:
        try:
            spend = SpendFile(cfg.model.spend_file, cfg.model.monthly_limit_usd * 1_000_000)
        except (OSError, SpendFileError) as e:
            raise config_module.ConfigError(f"model.spend_file: {type(e).__name__}") from None
    if adapter is None:
        if cfg.model.adapter == "anthropic" and cfg.model.key_file is not None:
            adapter = AnthropicApi(cfg.model.model_id, cfg.model.key_file)
        else:
            adapter = FakeLlm.from_file(cfg.model.fake_mode, cfg.model.fake_script)
    trace = TraceSink()
    gateway_kwargs: dict[str, Any] = {"trace": trace}
    if audit is not None:
        gateway_kwargs["audit"] = audit
    gateway = Gateway(
        adapter,
        PromptRegistry(),
        BudgetLedger(Budgets(cfg.limits.per_run_tokens, cfg.limits.per_assessment_tokens), spend),
        **gateway_kwargs,
    )
    limits = Limits(
        max_steps=cfg.limits.max_steps,
        max_tool_calls=cfg.limits.max_tool_calls,
        segment_seconds=cfg.limits.segment_seconds,
    )
    manager = RunManager(
        saver=saver,
        checkpointer=checkpointer,
        tools=tools,
        gateway=gateway,
        tokens=tokens,
        limits=limits,
        verification_keys=keys,
    )
    closers.append(manager.shutdown)

    def close() -> None:
        for closer in reversed(closers):
            closer()

    return Service(
        build_app(manager),
        manager,
        tokens,
        trace,
        lambda: int(saver.purge(cfg.checkpoints.retention_days)),
        close,
    )


def _purge_loop(service: Service, stop: threading.Event, interval: float = 3600.0) -> None:
    while not stop.wait(interval):
        try:
            removed = service.purge()
            if removed:
                _LOG.info("checkpoint purge removed %d threads", removed)
        except Exception as e:  # noqa: BLE001
            _LOG.warning("checkpoint purge failed: %s", type(e).__name__)


def run(cfg: config_module.Config) -> None:
    service = build_service(cfg)
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind((cfg.listen.host, cfg.listen.port))
    sock.listen(128)
    port = int(sock.getsockname()[1])
    ready = json.dumps({"port": port, "clientCertificateThumbprint": thumbprint(cfg.core.client_cert)})
    stop = threading.Event()

    @contextlib.asynccontextmanager
    async def lifespan(app: Starlette) -> AsyncIterator[None]:
        purger = threading.Thread(target=_purge_loop, args=(service, stop), daemon=True)
        purger.start()
        if cfg.listen.ready_file is not None:
            cfg.listen.ready_file.write_text(ready, encoding="utf-8")
        print(f"PSC_AI_READY {ready}", flush=True)  # noqa: T201 - the readiness contract
        try:
            yield
        finally:
            stop.set()

    service.app.router.lifespan_context = lifespan
    policy = PeerPolicy.from_files(cfg.tls.ca, cfg.tls.core_client_subject)
    server_config = uvicorn.Config(
        service.app,
        http=protocol_for(policy),
        ssl_context_factory=lambda _config, _default: server_context(cfg.tls),
        access_log=False,
        log_config=None,
        lifespan="on",
        timeout_graceful_shutdown=10,
    )
    try:
        uvicorn.Server(server_config).run(sockets=[sock])
    finally:
        service.close()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="psc_ai_orchestrator.server")
    parser.add_argument("--config", type=Path, required=True)
    args = parser.parse_args(argv)
    configure_logging()
    try:
        run(config_module.load(args.config))
    except config_module.ConfigError as e:
        _LOG.error("refusing to start: %s", e)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
