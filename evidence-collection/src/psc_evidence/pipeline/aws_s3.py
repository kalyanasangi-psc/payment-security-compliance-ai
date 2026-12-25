"""S3 implementation of the ``ObjectStore`` port (ADR-0010 amendment 11).

What the bucket policies demand, and this module does (``infrastructure/policies/s3/README.md``):

* Every write creates a new object with a single ``PutObject`` and ``If-None-Match: *``.
* Evidence names the tenant's own key by its full ARN, with the ``tenant`` and ``purpose`` context. The
  other two buckets use their default key.
* The stages may not list a bucket, so S3 answers 403 for a missing object.

Every call names the account that must own the bucket.
"""

from __future__ import annotations

import base64
import io
import json
import logging
import os
import re
from collections.abc import Callable
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, BinaryIO, Protocol, cast
from urllib.parse import urlsplit
from uuid import UUID

import botocore.session
from botocore.config import Config
from botocore.exceptions import ClientError, EndpointConnectionError
from botocore.loaders import Loader

from psc_evidence.pipeline.local import validate_key
from psc_evidence.pipeline.ports import (
    InvalidKeyError,
    ObjectExistsError,
    ObjectInfo,
    ObjectNotFoundError,
    StoreUnavailableError,
)

_LOG = logging.getLogger(__name__)
_MAX_KEY_FILE = 16 * 1024 * 1024


class TenantKeyMissingError(StoreUnavailableError):
    """No encryption key is known for the tenant. There is no other key to fall back to."""

    reason = "tenant_key_missing"


class TenantKeys(Protocol):
    def arn(self, tenant: str) -> str:
        """The full ARN of the tenant's key; :class:`TenantKeyMissingError`."""
        ...


class TenantKeyFile:
    """Tenant keys from a mounted JSON file, ``{"<tenant uuid>": "<key ARN>"}``. It is read for every
    lookup, so a new tenant needs no restart. An interim source: tenant provisioning must replace it
    before there are real customers (amendment 11)."""

    def __init__(self, path: Path, region: str, account_id: str) -> None:
        self._path = path
        prefix = re.escape(f"arn:aws:kms:{region}:{account_id}:key/mrk-")
        self._arn = re.compile(prefix + "[0-9a-f]{32}")
        self._read()  # a bad file stops the start

    def arn(self, tenant: str) -> str:
        try:
            keys = self._read()
        except (OSError, ValueError, RecursionError):
            raise TenantKeyMissingError("tenant key file") from None
        if tenant not in keys:
            _LOG.error("ALERT tenant %s has no encryption key", tenant)
            raise TenantKeyMissingError("tenant key")
        return keys[tenant]

    def usable(self) -> bool:
        """The worker takes no messages while the file is not: one bad entry stops all tenants."""
        try:
            if self._read():
                return True
            problem = "empty"
        except (OSError, ValueError, RecursionError) as e:
            problem = type(e).__name__
        _LOG.error("ALERT tenant key file unusable (%s)", problem)
        return False

    def _read(self) -> dict[str, str]:
        with self._path.open("rb") as file:
            data = file.read(_MAX_KEY_FILE + 1)
        if len(data) > _MAX_KEY_FILE:
            raise ValueError("tenant key file too large")
        keys = json.loads(data, object_pairs_hook=_unique)
        if not isinstance(keys, dict):
            raise ValueError("tenant key file: not an object")
        for tenant, arn in keys.items():
            if str(UUID(tenant)) != tenant or not isinstance(arn, str) or not self._arn.fullmatch(arn):
                raise ValueError("tenant key file: bad entry")
        if len(set(keys.values())) != len(keys):
            raise ValueError("tenant key file: two tenants share a key")
        return keys


def _unique(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    if len({name for name, _ in pairs}) != len(pairs):
        raise ValueError("duplicate names")
    return dict(pairs)


# Only what EKS gives a pod. No keys from the environment or files, and never the node's own role.
_CREDENTIALS = frozenset({"assume-role-with-web-identity", "container-role"})
_POD_IDENTITY = (
    "http://169.254.170.23/v1/credentials",
    "http://[fd00:ec2::23]/v1/credentials",
)
_CA_FILE = str(Path(botocore.__file__).with_name("cacert.pem"))


def aws_client(
    service: str, region: str, *, attempts: int, timeout: int = 60, emulator: str | None = None
) -> Any:
    """A botocore client for the region's own endpoint. Nothing in the environment or in AWS's
    configuration files can change where it sends or whom it trusts: no proxy, other endpoint or CA.
    ``emulator`` is for tests."""
    options: dict[str, Any] = {}
    if emulator is not None:  # never real credentials towards an emulator
        options = {
            "endpoint_url": emulator,
            "aws_access_key_id": "testing",
            "aws_secret_access_key": "testing",
            "aws_session_token": "testing",
        }
    session = _session(region)
    config = Config(
        # Without it links have version 2 in some regions, which does not sign If-None-Match.
        signature_version="s3v4" if service == "s3" else None,
        connect_timeout=5,
        read_timeout=timeout,
        retries={"total_max_attempts": attempts, "mode": "standard"},
        s3={
            "addressing_style": "path" if emulator else "virtual",
            "us_east_1_regional_endpoint": "regional",
            "use_accelerate_endpoint": False,
        },
    )
    client = session.create_client(service, config=config, **options)
    expected = f"{service}.{region}.amazonaws.com"

    def check(request: Any, **_: object) -> None:
        """Also stops botocore from following S3 to a bucket in another region."""
        url = urlsplit(request.url)
        host = url.hostname or ""
        if emulator is not None:
            right = f"{url.scheme}://{url.netloc}" == emulator
        else:
            right = url.scheme == "https" and (
                host == expected or (service == "s3" and host.endswith("." + expected))
            )
        if not right:
            raise EndpointConnectionError(endpoint_url="unexpected host")

    client.meta.events.register_first("before-send", check)
    return client


def _check_environment() -> None:
    """:class:`ValueError` for variables that would run other code or send the pod's token elsewhere."""
    if any(name.startswith("BOTOCORE_EXPERIMENTAL") for name in os.environ):
        raise ValueError("botocore plugins are not allowed")
    uri = os.environ.get("AWS_CONTAINER_CREDENTIALS_FULL_URI")
    if "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI" in os.environ or uri not in (None, *_POD_IDENTITY):
        raise ValueError("credentials come only from the EKS pod identity agent")


def _session(region: str) -> Any:
    _check_environment()
    session = botocore.session.get_session()
    for name in ("config_file", "credentials_file"):
        session.set_config_variable(name, os.devnull)
    # Only botocore's own service models, not those of the home directory.
    models = Loader(extra_search_paths=[Loader.BUILTIN_DATA_PATH], include_default_search_paths=False)
    session.register_component("data_loader", models)
    session.set_config_variable("csm_enabled", False)  # would report calls, with the session token
    session.set_config_variable("ca_bundle", _CA_FILE)
    # The defaults hold for the client that fetches the credentials (STS) as well.
    session.set_default_client_config(
        Config(
            region_name=region,
            connect_timeout=5,
            read_timeout=10,
            proxies={},
            ignore_configured_endpoint_urls=True,
            use_fips_endpoint=False,
            use_dualstack_endpoint=False,
        )
    )
    session.set_config_variable("region", region)
    session.set_config_variable("sts_regional_endpoints", "regional")
    resolver = session.get_component("credential_provider")
    resolver.providers = [p for p in resolver.providers if p.METHOD in _CREDENTIALS]
    return session


def s3_client(region: str, emulator: str | None = None) -> Any:
    # One attempt: the stages retry themselves, and a hidden retry of a write that had succeeded
    # would find its own object and report the name as taken.
    return aws_client("s3", region, attempts=1, emulator=emulator)


class S3ObjectStore:
    """One bucket. ``tenant_keys`` is set for the evidence bucket only."""

    def __init__(
        self, client: Any, bucket: str, account_id: str, tenant_keys: TenantKeys | None = None
    ) -> None:
        self._client = client
        self._bucket = bucket
        self._account_id = account_id
        self._tenant_keys = tenant_keys

    def head(self, key: str) -> ObjectInfo:
        """Asks with GET and leaves the body: the answer to a HEAD does not say why it was refused."""
        answer = self._read(self._client.get_object, key)
        answer["Body"].close()
        modified = answer.get("LastModified")
        return ObjectInfo(
            int(answer["ContentLength"]),
            str(answer.get("ContentType") or "application/octet-stream"),
            modified.astimezone(UTC) if isinstance(modified, datetime) else None,
        )

    def is_free(self, key: str) -> bool:
        try:
            self._read(self._client.get_object, key, expected=True)["Body"].close()
        except ObjectNotFoundError:
            return True
        return False

    def open_run(self, key: str) -> tuple[BinaryIO, int, str | None]:
        """The object's content, its size, and the run its signed link was made for (:meth:`sign_write`)."""
        answer = self._read(self._client.get_object, key, expected=True)
        stream = cast(BinaryIO, _Download(answer["Body"]))
        return stream, int(answer["ContentLength"]), answer.get("Metadata", {}).get("run")

    def sign_read(self, key: str, seconds: int) -> str:
        """A link to read this one object. Whoever has it needs no other right: treat it as a secret."""
        return self._sign("get_object", key, seconds)

    def sign_write(self, key: str, run: str, seconds: int) -> str:
        """A link to create this one object. The signature covers the headers ``If-None-Match: *``,
        the content type and ``run``, so its user can neither replace an object nor pass for another run."""
        return self._sign(
            "put_object",
            key,
            seconds,
            ContentType="application/json",
            IfNoneMatch="*",
            Metadata={"run": run},
        )

    def _sign(self, action: str, key: str, seconds: int, **more: Any) -> str:
        validate_key(key)
        named = {"Bucket": self._bucket, "Key": key, "ExpectedBucketOwner": self._account_id}
        try:
            link = self._client.generate_presigned_url(action, Params=named | more, ExpiresIn=seconds)
        except Exception as e:  # noqa: BLE001 - as below
            raise self._unavailable("sign", e) from None
        if "X-Amz-Algorithm=AWS4-HMAC-SHA256&" not in link:
            raise StoreUnavailableError("sign")
        return str(link)

    def open(self, key: str) -> BinaryIO:
        return cast(BinaryIO, _Download(self._read(self._client.get_object, key)["Body"]))

    def get(self, key: str, max_bytes: int) -> bytes:
        with self.open(key) as stream:
            data = stream.read(max_bytes + 1)
        if len(data) > max_bytes:
            raise StoreUnavailableError("object larger than the read limit")
        return data

    def put(self, key: str, data: bytes, content_type: str) -> None:
        """The key must be new here too: the bucket refuses to replace an object."""
        try:
            self.put_new(key, data, content_type)
        except ObjectExistsError:
            raise StoreUnavailableError("the key is taken") from None

    def put_new(self, key: str, data: bytes, content_type: str) -> None:
        validate_key(key)
        encryption = self._encryption(key)
        try:
            self._client.put_object(
                Bucket=self._bucket,
                Key=key,
                Body=data,
                ContentType=content_type,
                IfNoneMatch="*",
                ExpectedBucketOwner=self._account_id,
                **encryption,
            )
        except ClientError as e:
            if _status(e) == 412:
                raise ObjectExistsError(key) from None
            raise self._unavailable("write", e) from None  # 409 (a write at the same time) too
        except Exception as e:  # noqa: BLE001 - botocore raises more than its own error classes
            raise self._unavailable("write", e) from None

    def delete(self, key: str) -> None:
        validate_key(key)
        try:
            self._client.delete_object(Bucket=self._bucket, Key=key, ExpectedBucketOwner=self._account_id)
        except Exception as e:  # noqa: BLE001 - as above
            raise self._unavailable("delete", e) from None

    def _encryption(self, key: str) -> dict[str, str]:
        if self._tenant_keys is None:
            return {}  # the bucket's default key; the policy refuses any other
        tenant = key.split("/")[0]
        try:
            if str(UUID(tenant)) != tenant:
                raise ValueError(tenant)
        except ValueError:
            raise InvalidKeyError("the key names no tenant") from None
        context = json.dumps({"purpose": "evidence-object", "tenant": tenant}, separators=(",", ":"))
        return {
            "ServerSideEncryption": "aws:kms",
            "SSEKMSKeyId": self._tenant_keys.arn(tenant),
            "SSEKMSEncryptionContext": base64.b64encode(context.encode("ascii")).decode("ascii"),
        }

    def _read(
        self, call: Callable[..., dict[str, Any]], key: str, *, expected: bool = False
    ) -> dict[str, Any]:
        """``expected``: that the object is missing is nothing unusual."""
        validate_key(key)
        try:
            return call(Bucket=self._bucket, Key=key, ExpectedBucketOwner=self._account_id)
        except ClientError as e:
            # Getting the credentials can fail in here too; then S3 was never asked.
            asked = e.operation_name == "GetObject"
            if asked and _status(e) == 403 and _code(e) == "AccessDenied":
                # The usual answer for a missing object, but a wrong policy looks the same.
                if not expected:
                    _LOG.warning("s3 %s: a read was refused, taken as a missing object", self._bucket)
                raise ObjectNotFoundError(key) from None
            if asked and _code(e) == "NoSuchKey":
                raise ObjectNotFoundError(key) from None
            raise self._unavailable("read", e) from None
        except Exception as e:  # noqa: BLE001 - as above
            raise self._unavailable("read", e) from None

    def _unavailable(self, action: str, e: Exception) -> StoreUnavailableError:
        # Codes only: an error text may quote the request.
        detail = f"{_status(e)} {_code(e)}" if isinstance(e, ClientError) else type(e).__name__
        _LOG.warning("s3 %s: %s failed (%s)", self._bucket, action, detail)
        return StoreUnavailableError("s3")


class _Download(io.BufferedIOBase):
    """A response body whose failures, also in the middle, are the port's."""

    def __init__(self, body: Any) -> None:
        super().__init__()
        self._body = body

    def readable(self) -> bool:
        return True

    def read(self, size: int | None = -1, /) -> bytes:
        """Fewer bytes than asked for only at the end. A connection that breaks looks like the end too;
        botocore compares the length with what S3 announced when a read finds nothing more."""
        try:
            if size is None or size < 0:
                return cast(bytes, self._body.read())
            data = bytearray()
            while len(data) < size:
                chunk = self._body.read(size - len(data))
                if not chunk:
                    break
                data += chunk
            return bytes(data)
        except Exception as e:  # noqa: BLE001 - as above
            _LOG.warning("s3: download broken off (%s)", type(e).__name__)
            raise StoreUnavailableError("s3 download") from None

    def close(self) -> None:
        if not self.closed:
            self._body.close()
        super().close()


def _status(e: ClientError) -> int:
    return int(e.response.get("ResponseMetadata", {}).get("HTTPStatusCode", 0))


def _code(e: ClientError) -> str:
    code = str(e.response.get("Error", {}).get("Code", ""))
    return code if re.fullmatch(r"[A-Za-z0-9.]{1,64}", code) else "unknown"
