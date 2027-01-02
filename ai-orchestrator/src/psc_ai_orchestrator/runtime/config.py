"""Service configuration (a TOML file; paths are relative to the file's directory).

Refusals at start-up:
* ``model.adapter = "bedrock"``: the Bedrock adapter is disabled until B-03 (ADR-0004 amendment).
* ``model.adapter = "fake"`` outside the ``local`` and ``test`` profiles: until B-03 a production
  service has no model and therefore refuses to start.
* ``model.adapter = "anthropic"`` outside the same profiles, without a private key file or without the
  file that counts what is spent, or with a monthly limit above the approved one.
* ``checkpoints.mode = "memory"``, a generated KEK or a missing OBO verification key outside the
  ``local`` and ``test`` profiles; a KEK or password file (and, outside local/test, a TLS private
  key) readable by group or others.
* a Core client subject without the single common name, missing certificate files.
"""

from __future__ import annotations

import tomllib
from pathlib import Path
from typing import Literal

from cryptography import x509
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from psc_ai_orchestrator.gateway.adapters.anthropic_api import PRICES


class ConfigError(ValueError):
    pass


class _Section(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)


class Listen(_Section):
    host: str = "127.0.0.1"
    port: int = Field(default=8443, ge=0, le=65535)
    ready_file: Path | None = None


class Tls(_Section):
    ca: Path
    server_cert: Path
    server_key: Path
    core_client_subject: str


class Core(_Section):
    host: str
    port: int = Field(ge=1, le=65535)
    client_cert: Path
    client_key: Path
    # Core's OBO verification public key(s), PEM (P-256). Required outside local/test; when set,
    # every token Core sends is verified before its tenant is used for checkpoint keys.
    obo_public_key: Path | None = None
    timeout_seconds: float = Field(default=15.0, gt=0, le=60)


class Checkpoints(_Section):
    mode: Literal["postgres", "memory"] = "postgres"
    host: str = "127.0.0.1"
    port: int = Field(default=5432, ge=1, le=65535)
    database: str = "psc_checkpoints"
    user: str = "psc_checkpoints"
    password_file: Path | None = None
    kek_file: Path | None = None
    ssl: bool = True
    pool_size: int = Field(default=4, ge=1, le=64)
    retention_days: int = Field(default=30, ge=1, le=30)


class Model(_Section):
    adapter: Literal["fake", "anthropic", "bedrock"] = "fake"
    fake_mode: Literal["scripted", "adversarial"] = "scripted"
    fake_script: Path | None = None
    # Claude through Anthropic's API (ADR-0004 amendment 2): local and test profiles only.
    model_id: str = "claude-opus-5-5"
    key_file: Path | None = None
    # The money spent this month and the tokens per assessment; every program of this machine that
    # calls a model names the same file.
    spend_file: Path | None = None
    monthly_limit_usd: int = Field(default=50, ge=1, le=50)


class LimitsConfig(_Section):
    max_steps: int = Field(default=200, ge=1, le=200)
    # Of Core's 500; the last 10 are for the end of the run.
    max_tool_calls: int = Field(default=490, ge=1, le=490)
    segment_seconds: float = Field(default=1800.0, gt=0, le=1800.0)
    per_run_tokens: int = Field(default=200_000, ge=1)
    per_assessment_tokens: int = Field(default=2_000_000, ge=1)


class Config(_Section):
    profile: Literal["local", "test", "production"] = "production"
    listen: Listen = Field(default_factory=Listen)
    tls: Tls
    core: Core
    checkpoints: Checkpoints = Field(default_factory=Checkpoints)
    model: Model = Field(default_factory=Model)
    limits: LimitsConfig = Field(default_factory=LimitsConfig)


_PATH_KEYS = {
    "ca",
    "server_cert",
    "server_key",
    "client_cert",
    "client_key",
    "password_file",
    "kek_file",
    "fake_script",
    "key_file",
    "spend_file",
    "ready_file",
}


def _paths(base: Path, data: dict[str, object]) -> dict[str, object]:
    out: dict[str, object] = {}
    for key, value in data.items():
        if isinstance(value, dict):
            out[key] = _paths(base, value)
        elif key in _PATH_KEYS and isinstance(value, str):
            path = Path(value)
            out[key] = path if path.is_absolute() else (base / path)
        else:
            out[key] = value
    return out


def load(path: Path) -> Config:
    try:
        raw = tomllib.loads(path.read_text(encoding="utf-8"))
        config = Config.model_validate(_paths(path.resolve().parent, raw))
    except (OSError, tomllib.TOMLDecodeError) as e:
        raise ConfigError(f"cannot read the configuration: {type(e).__name__}") from None
    except ValidationError as e:
        fields = sorted({".".join(str(p) for p in err["loc"]) for err in e.errors()})
        raise ConfigError(f"invalid configuration: {', '.join(fields)}") from None
    validate(config)
    return config


def validate(config: Config) -> None:
    relaxed = config.profile in ("local", "test")
    if config.core.obo_public_key is None and not relaxed:
        raise ConfigError("core.obo_public_key is required outside the local and test profiles")
    if config.model.adapter == "bedrock":
        raise ConfigError("the Bedrock adapter is disabled until B-03 is approved (ADR-0004 amendment)")
    if config.model.adapter == "fake" and not relaxed:
        raise ConfigError(
            "the fake model is allowed only in the local and test profiles; "
            "production has no model until B-03"
        )
    if config.model.adapter == "anthropic":
        if not relaxed:
            raise ConfigError(
                "Anthropic's API is allowed only in the local and test profiles, with synthetic data "
                "(ADR-0004 amendment 2)"
            )
        if config.model.key_file is None or config.model.spend_file is None:
            raise ConfigError("model.key_file and model.spend_file are required for Anthropic's API")
        if config.model.model_id not in PRICES:
            raise ConfigError("model.model_id is not an approved model")
        private_file(config.model.key_file)
    if config.checkpoints.mode == "memory" and not relaxed:
        raise ConfigError("in-memory checkpoints are allowed only in the local and test profiles")
    if config.checkpoints.mode == "postgres":
        if config.checkpoints.password_file is None:
            raise ConfigError("checkpoints.password_file is required")
        if config.checkpoints.kek_file is None and not relaxed:
            raise ConfigError("checkpoints.kek_file is required outside the local and test profiles")
        if not config.checkpoints.ssl and not relaxed:
            raise ConfigError("checkpoints.ssl is required outside the local and test profiles")
    try:
        subject = x509.Name.from_rfc4514_string(config.tls.core_client_subject)
    except ValueError:
        raise ConfigError("tls.core_client_subject is not a distinguished name") from None
    if len(subject.get_attributes_for_oid(x509.NameOID.COMMON_NAME)) != 1:
        raise ConfigError("tls.core_client_subject must have a single common name")
    for file in (
        config.tls.ca,
        config.tls.server_cert,
        config.tls.server_key,
        config.core.client_cert,
        config.core.client_key,
    ):
        if not file.is_file():
            raise ConfigError(f"missing file for {file.name}")
    # The KEK and the database password always; TLS private keys outside local/test (test PKIs
    # such as Core's TestCa write PEM files with default permissions).
    secrets = [f for f in (config.checkpoints.kek_file, config.checkpoints.password_file) if f is not None]
    if not relaxed:
        secrets += [config.tls.server_key, config.core.client_key]
    for file in secrets:
        private_file(file)


def private_file(file: Path) -> None:
    """A key, KEK or password file must exist and be readable by its owner only (0600 or stricter)."""
    try:
        mode = file.stat().st_mode
    except OSError:
        raise ConfigError(f"missing file for {file.name}") from None
    if mode & 0o077:
        raise ConfigError(f"{file.name} must not be readable by group or others (0600 or stricter)")
