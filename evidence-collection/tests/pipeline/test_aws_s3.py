"""The S3 adapter (ADR-0010 amendment 11): the rules of the port, which hold for the local store too, what
is really sent, and answers the emulator cannot give. Synthetic data only."""

from __future__ import annotations

import base64
import json
import logging
import socket
import threading
from collections.abc import Callable, Iterator
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit
from uuid import uuid4

import botocore
import pytest
from aws_emulator import ACCOUNT, REGION, Aws
from botocore.awsrequest import AWSResponse
from botocore.credentials import Credentials
from botocore.exceptions import ClientError, EndpointConnectionError
from botocore.loaders import Loader

from psc_evidence.pipeline import aws_s3
from psc_evidence.pipeline.aws_s3 import (
    S3ObjectStore,
    TenantKeyFile,
    TenantKeyMissingError,
    aws_client,
    s3_client,
)
from psc_evidence.pipeline.local import LocalObjectStore
from psc_evidence.pipeline.ports import (
    InvalidKeyError,
    ObjectExistsError,
    ObjectNotFoundError,
    ObjectStore,
    StoreUnavailableError,
)

# ---------- The port's rules, for both stores ----------


@pytest.fixture(params=["local", "s3"])
def store(request: pytest.FixtureRequest, tmp_path: Path) -> ObjectStore:
    if request.param == "local":
        return LocalObjectStore(tmp_path / "store")
    aws: Aws = request.getfixturevalue("aws")
    return aws.store("intermediate")


def test_an_object_comes_back_as_it_was_written(store: ObjectStore) -> None:
    store.put("a/b", b"content", "text/csv")
    info = store.head("a/b")
    assert (info.size, info.content_type) == (7, "text/csv")
    assert info.modified is not None and info.modified.utcoffset() is not None
    assert store.get("a/b", 7) == b"content"
    with store.open("a/b") as stream:
        assert (stream.read(3), stream.read(), stream.read(1)) == (b"con", b"tent", b"")


def test_an_empty_object(store: ObjectStore) -> None:
    store.put("a/b", b"", "text/plain")
    assert store.head("a/b").size == 0 and store.get("a/b", 0) == b""


def test_a_create_only_write_never_replaces(store: ObjectStore) -> None:
    store.put_new("a/b", b"first", "text/plain")
    with pytest.raises(ObjectExistsError):
        store.put_new("a/b", b"second", "text/csv")
    assert store.get("a/b", 100) == b"first" and store.head("a/b").content_type == "text/plain"


def test_a_missing_object(store: ObjectStore) -> None:
    for read in (store.head, store.open, lambda key: store.get(key, 1)):
        with pytest.raises(ObjectNotFoundError):
            read("a/none")
    store.delete("a/none")  # deleting it is no error


def test_a_deleted_object_is_gone_and_its_key_free(store: ObjectStore) -> None:
    store.put_new("a/b", b"x", "text/plain")
    store.delete("a/b")
    with pytest.raises(ObjectNotFoundError):
        store.head("a/b")
    store.put_new("a/b", b"y", "text/plain")


def test_the_read_limit(store: ObjectStore) -> None:
    store.put("a/b", b"12345", "text/plain")
    with pytest.raises(StoreUnavailableError):
        store.get("a/b", 4)


@pytest.mark.parametrize("key", ["", "/a", "a//b", "../a", "a/../b", ".a", "a b", "a/b\n", "a/" + "x" * 200])
def test_bad_keys_are_refused(store: ObjectStore, key: str) -> None:
    for call in (
        store.head,
        store.open,
        store.delete,
        lambda k: store.put(k, b"", "text/plain"),
        lambda k: store.put_new(k, b"", "text/plain"),
    ):
        with pytest.raises(InvalidKeyError):
            call(key)


# ---------- What is sent ----------


def _record(client: Any) -> list[Any]:
    sent: list[Any] = []

    def keep(request: Any, **_: object) -> None:
        sent.append(request)

    client.meta.events.register("before-send.s3", keep)
    return sent


def _header(request: Any, name: str) -> str | None:
    value = request.headers.get(name)
    return value.decode() if isinstance(value, bytes) else value


def test_every_call_names_the_bucket_owner(aws: Aws) -> None:
    client = s3_client(REGION, aws.url)
    sent = _record(client)
    store = aws.store("intermediate", client)
    store.put_new("a/b", b"x", "text/plain")
    store.put("a/c", b"x", "text/plain")
    store.head("a/b")
    store.get("a/b", 1)
    store.delete("a/b")
    assert [r.method for r in sent] == ["PUT", "PUT", "GET", "GET", "DELETE"]
    assert {_header(r, "x-amz-expected-bucket-owner") for r in sent} == {ACCOUNT}
    assert [_header(r, "If-None-Match") for r in sent[:2]] == ["*", "*"]
    # The bucket's default key applies; naming another would be refused.
    assert not [h for r in sent for h in r.headers if h.lower().startswith("x-amz-server-side")]


def test_evidence_is_encrypted_with_the_tenants_key(aws: Aws) -> None:
    client = s3_client(REGION, aws.url)
    sent = _record(client)
    tenant, other = uuid4(), uuid4()
    arn, _ = aws.add_tenant(tenant), aws.add_tenant(other)
    aws.store("evidence", client).put(f"{tenant}/{uuid4()}/{uuid4()}", b"{}", "application/json")
    [request] = sent
    assert _header(request, "x-amz-server-side-encryption") == "aws:kms"
    assert _header(request, "x-amz-server-side-encryption-aws-kms-key-id") == arn
    context = _header(request, "x-amz-server-side-encryption-context")
    assert context is not None
    assert json.loads(base64.b64decode(context)) == {"purpose": "evidence-object", "tenant": str(tenant)}
    assert _header(request, "If-None-Match") == "*"


def test_a_tenant_without_a_key_gets_no_other(aws: Aws, caplog: pytest.LogCaptureFixture) -> None:
    client = s3_client(REGION, aws.url)
    sent = _record(client)
    aws.add_tenant(uuid4())
    tenant = uuid4()
    store = aws.store("evidence", client)
    key = f"{tenant}/{uuid4()}/{uuid4()}"
    with pytest.raises(TenantKeyMissingError) as e:
        store.put(key, b"{}", "application/json")
    assert e.value.reason == "tenant_key_missing" and sent == [] and "ALERT tenant" in caplog.text
    with pytest.raises(InvalidKeyError):
        store.put("no-tenant/x", b"{}", "application/json")
    aws.add_tenant(tenant)  # a new entry counts without a restart
    store.put(key, b"{}", "application/json")
    keys = TenantKeyFile(aws.keys_file, REGION, ACCOUNT)
    assert keys.usable()
    for broken in ("{", "[" * 100_000):
        aws.keys_file.write_text(broken)
        assert not keys.usable()
    with pytest.raises(TenantKeyMissingError):
        store.put(key + "0", b"{}", "application/json")


_ARN = f"arn:aws:kms:{REGION}:{ACCOUNT}:key/mrk-{'a' * 32}"
_TENANT = "6f1c3b1e-8f3a-4b57-9a53-0d9f5a1f2c11"


@pytest.mark.parametrize(
    "text",
    [
        "",
        "[]",
        json.dumps({_TENANT.upper(): _ARN}),
        json.dumps({"x": _ARN}),
        json.dumps({_TENANT: 1}),
        json.dumps({_TENANT: _ARN.replace(REGION, "us-east-1")}),
        json.dumps({_TENANT: _ARN.replace(ACCOUNT, "0" * 12)}),
        json.dumps({_TENANT: "alias/tenant"}),
        json.dumps({_TENANT: _ARN + "\n"}),
        json.dumps({_TENANT: _ARN, str(uuid4()): _ARN}),
        f'{{"{_TENANT}": "{_ARN}", "{_TENANT}": "{_ARN[:-1]}b"}}',
    ],
)
def test_a_bad_key_file_stops_the_start(tmp_path: Path, text: str) -> None:
    file = tmp_path / "keys.json"
    file.write_text(text)
    with pytest.raises(ValueError):
        TenantKeyFile(file, REGION, ACCOUNT)


_REDIRECTS = {
    "AWS_ENDPOINT_URL": "https://elsewhere.invalid",
    "AWS_ENDPOINT_URL_S3": "https://elsewhere.invalid",
    "AWS_ENDPOINT_URL_SQS": "https://elsewhere.invalid",
    "AWS_ENDPOINT_URL_STS": "https://elsewhere.invalid",
    "AWS_USE_FIPS_ENDPOINT": "true",
    "AWS_USE_DUALSTACK_ENDPOINT": "true",
    "AWS_CA_BUNDLE": "/nonexistent/ca.pem",
    "REQUESTS_CA_BUNDLE": "/nonexistent/ca.pem",
    "HTTPS_PROXY": "http://127.0.0.1:9",
    "https_proxy": "http://127.0.0.1:9",
    "ALL_PROXY": "http://127.0.0.1:9",
    "AWS_CSM_ENABLED": "true",
    "AWS_CSM_HOST": "elsewhere.invalid",
}


@pytest.fixture
def hostile(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    for name, value in _REDIRECTS.items():
        monkeypatch.setenv(name, value)
    config = tmp_path / "aws-config"
    config.write_text(
        "[default]\nendpoint_url = https://elsewhere.invalid\nca_bundle = /nonexistent\n"
        "aws_access_key_id = file\naws_secret_access_key = file\n"
        "s3 =\n  use_accelerate_endpoint = true\n  use_dualstack_endpoint = true\n"
    )
    monkeypatch.setenv("AWS_CONFIG_FILE", str(config))
    monkeypatch.setenv("AWS_SHARED_CREDENTIALS_FILE", str(config))
    monkeypatch.setenv("AWS_ACCESS_KEY_ID", "env")
    monkeypatch.setenv("AWS_SECRET_ACCESS_KEY", "env")


@pytest.mark.parametrize(
    ("name", "value"),
    [
        ("BOTOCORE_EXPERIMENTAL__PLUGINS", "x=y"),
        ("AWS_CONTAINER_CREDENTIALS_FULL_URI", "https://elsewhere.invalid/"),
        ("AWS_CONTAINER_CREDENTIALS_FULL_URI", "http://127.0.0.1/"),
        ("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", "/x"),
    ],
)
def test_variables_that_would_leak_the_pods_token_stop_the_start(
    monkeypatch: pytest.MonkeyPatch, name: str, value: str
) -> None:
    monkeypatch.setenv(name, value)
    with pytest.raises(ValueError):
        aws_client("s3", REGION, attempts=1)


def test_eks_pod_identity_works(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    token = tmp_path / "token"
    token.write_text("pod-token")
    monkeypatch.setenv("AWS_CONTAINER_CREDENTIALS_FULL_URI", "http://169.254.170.23/v1/credentials")
    monkeypatch.setenv("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", str(token))
    asked: list[tuple[str, object]] = []

    class Answer:
        status_code = 200
        content = json.dumps(
            {"AccessKeyId": "a", "SecretAccessKey": "b", "Token": "c", "Expiration": "2099-01-01T00:00:00Z"}
        ).encode()

    def send(_self: Any, request: Any) -> Answer:
        asked.append((request.url, request.headers.get("Authorization")))
        return Answer()

    monkeypatch.setattr("botocore.httpsession.URLLib3Session.send", send)
    client = aws_client("s3", REGION, attempts=1)
    assert client._request_signer._credentials.get_frozen_credentials().access_key == "a"
    assert asked == [("http://169.254.170.23/v1/credentials", "pod-token")]


def _sent_url(client: Any, call: Callable[[], object]) -> str:
    urls: list[str] = []

    def answer(request: Any, **_: object) -> AWSResponse:
        urls.append(request.url)
        return AWSResponse(request.url, 200, {}, _Raw(b"" if "s3" in request.url else b"{}"))

    client.meta.events.register_last("before-send", answer)
    client._request_signer._credentials = Credentials("a", "b")
    call()
    [url] = urls
    return url


@pytest.mark.usefixtures("hostile")
def test_no_monitoring_and_only_the_built_in_service_models() -> None:
    session = aws_s3._session(REGION)
    assert session._create_csm_monitor() is None
    assert session.get_component("data_loader").search_paths == [Loader.BUILTIN_DATA_PATH]


@pytest.mark.usefixtures("hostile")
@pytest.mark.parametrize("region", [REGION, "us-east-1"])
def test_the_environment_cannot_redirect_or_intercept(region: str) -> None:
    s3, sqs = (aws_client(service, region, attempts=1) for service in ("s3", "sqs"))
    url = _sent_url(s3, lambda: s3.put_object(Bucket="psc-x", Key="a/b", Body=b"x"))
    assert url.startswith(f"https://psc-x.s3.{region}.amazonaws.com/a/b")
    url = _sent_url(sqs, lambda: sqs.send_message(QueueUrl=f"https://sqs.{region}.amazonaws.com/1/q",
                                                  MessageBody="x"))  # fmt: skip
    assert url.startswith(f"https://sqs.{region}.amazonaws.com/")
    for client in (s3, sqs):
        http = client._endpoint.http_session
        assert http._proxy_config._proxies == {}
        assert http._verify == str(Path(botocore.__file__).with_name("cacert.pem"))


@pytest.mark.usefixtures("hostile")
def test_credentials_come_from_the_pods_role_only(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    """Not from the environment, files or the node. Those of the pod come from the region's own STS."""
    client = aws_client("s3", REGION, attempts=1)
    store = S3ObjectStore(client, "psc-x", ACCOUNT)
    with pytest.raises(StoreUnavailableError):
        store.delete("a/b")
    token = tmp_path / "token"
    token.write_text("token")
    monkeypatch.setenv("AWS_WEB_IDENTITY_TOKEN_FILE", str(token))
    monkeypatch.setenv("AWS_ROLE_ARN", f"arn:aws:iam::{ACCOUNT}:role/psc-x")
    seen: list[tuple[str, object]] = []

    def send(self: Any, request: Any) -> None:
        seen.append((request.url, self._verify))
        raise EndpointConnectionError(endpoint_url="x")

    monkeypatch.setattr("botocore.httpsession.URLLib3Session.send", send)
    monkeypatch.setattr("time.sleep", lambda _s: None)
    store = S3ObjectStore(aws_client("s3", REGION, attempts=1), "psc-x", ACCOUNT)
    with pytest.raises(StoreUnavailableError):
        store.delete("a/b")
    ca = str(Path(botocore.__file__).with_name("cacert.pem"))
    assert set(seen) == {(f"https://sts.{REGION}.amazonaws.com/", ca)}


def test_a_bucket_in_another_region_is_not_followed(aws: Aws) -> None:
    """S3 answers 301 with the region; botocore would sign and send the request there."""
    client = aws_client("s3", REGION, attempts=1)
    client._request_signer._credentials = Credentials("a", "b")
    hosts: list[str] = []

    def answer(request: Any, **_: object) -> AWSResponse:
        hosts.append(str(urlsplit(request.url).hostname))
        text = b"<Error><Code>PermanentRedirect</Code></Error>"
        return AWSResponse(request.url, 301, {"x-amz-bucket-region": "us-west-2"}, _Raw(text))

    client.meta.events.register_last("before-send", answer)
    with pytest.raises(StoreUnavailableError):
        S3ObjectStore(client, "psc-x", ACCOUNT).put_new("a/b", b"x", "text/plain")
    assert hosts == [f"psc-x.s3.{REGION}.amazonaws.com"]


# ---------- Answers the emulator cannot give ----------


class _Raw:
    def __init__(self, data: bytes) -> None:
        self._data = data

    def stream(self, *_: object, **__: object) -> Iterator[bytes]:
        yield self._data


def _answering(aws: Aws, status: int, code: str) -> tuple[S3ObjectStore, list[int]]:
    client = s3_client(REGION, aws.url)
    calls: list[int] = []
    text = f"<Error><Code>{code}</Code><Message>secret-in-message</Message></Error>".encode()

    def answer(request: Any, **_: object) -> AWSResponse:
        calls.append(status)
        return AWSResponse(request.url, status, {}, _Raw(b"" if request.method == "HEAD" else text))

    client.meta.events.register("before-send.s3", answer)
    return aws.store("intermediate", client), calls


Call = Callable[[S3ObjectStore], object]
READS: list[Call] = [lambda s: s.head("a/b"), lambda s: s.get("a/b", 1)]
CHANGES: list[Call] = [
    lambda s: s.put_new("a/b", b"x", "text/plain"),
    lambda s: s.put("a/b", b"x", "text/plain"),
    lambda s: s.delete("a/b"),
]


def test_a_refused_read_is_a_missing_object(aws: Aws, caplog: pytest.LogCaptureFixture) -> None:
    store, _ = _answering(aws, 403, "AccessDenied")
    for read in READS:
        with pytest.raises(ObjectNotFoundError):
            read(store)
    assert caplog.text.count("a read was refused") == 2


@pytest.mark.parametrize(
    ("status", "code"),
    [(403, "AccessDenied"), (409, "ConditionalRequestConflict"), (404, "NoSuchBucket"),
     (500, "InternalError"), (503, "SlowDown"), (400, "KMS.DisabledException")],
)  # fmt: skip
def test_a_refused_change_is_unavailable_and_not_repeated_here(
    aws: Aws, caplog: pytest.LogCaptureFixture, status: int, code: str
) -> None:
    store, calls = _answering(aws, status, code)
    for change in CHANGES:
        with pytest.raises(StoreUnavailableError):
            change(store)
    assert len(calls) == len(CHANGES)  # one request each: the stages retry
    assert "secret-in-message" not in caplog.text


@pytest.mark.parametrize(
    ("status", "code"),
    [(500, "InternalError"), (503, "SlowDown"), (403, "RequestTimeTooSkewed"), (403, "InvalidAccessKeyId"),
     (403, "SignatureDoesNotMatch"), (403, "KMS.AccessDeniedException"), (404, "NoSuchBucket")],
)  # fmt: skip
def test_a_failing_read_is_unavailable(aws: Aws, status: int, code: str) -> None:
    store, _ = _answering(aws, status, code)
    for read in READS:
        with pytest.raises(StoreUnavailableError):
            read(store)


@pytest.mark.parametrize(
    "error",
    [
        ClientError(
            {"Error": {"Code": "AccessDenied"}, "ResponseMetadata": {"HTTPStatusCode": 403}},  # type: ignore[typeddict-item]
            "AssumeRoleWithWebIdentity",
        ),
        RuntimeError("Credentials were refreshed, but the refreshed credentials are still expired."),
        Exception("Unable to parse response"),
    ],
)
def test_errors_from_inside_the_library_are_unavailable(
    aws: Aws, caplog: pytest.LogCaptureFixture, error: Exception
) -> None:
    """For example no credentials: S3 was never asked, so nothing is missing."""

    class Failing:
        def __getattr__(self, _name: str) -> Callable[..., object]:
            def call(**_: object) -> object:
                raise error

            return call

    store = aws.store("intermediate", Failing())
    for call in READS + CHANGES:
        with pytest.raises(StoreUnavailableError):
            call(store)
    assert "refreshed" not in caplog.text


def test_a_missing_bucket_is_not_a_missing_object(aws: Aws) -> None:
    store = S3ObjectStore(aws.s3, f"psc-none-{uuid4().hex}", ACCOUNT)
    with pytest.raises(StoreUnavailableError):
        store.get("a/b", 1)


def test_a_taken_key_on_an_ordinary_write_is_unavailable(aws: Aws) -> None:
    store = aws.store("intermediate")
    store.put("a/b", b"x", "text/plain")
    with pytest.raises(StoreUnavailableError):
        store.put("a/b", b"y", "text/plain")


def test_no_connection(aws: Aws) -> None:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    store = aws.store("intermediate", s3_client(REGION, f"http://127.0.0.1:{port}"))
    for call in READS + CHANGES:
        with pytest.raises(StoreUnavailableError):
            call(store)


def test_a_broken_download_is_never_taken_as_complete(caplog: pytest.LogCaptureFixture) -> None:
    """The server promises 100 bytes, sends 10 and hangs up."""
    listener = socket.create_server(("127.0.0.1", 0))

    def serve() -> None:
        for _ in range(2):
            connection, _address = listener.accept()
            with connection:
                connection.recv(65536)
                connection.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n0123456789")

    thread = threading.Thread(target=serve, daemon=True)
    thread.start()
    url = f"http://127.0.0.1:{listener.getsockname()[1]}"
    store = S3ObjectStore(s3_client(REGION, url), "psc-broken", ACCOUNT)
    with caplog.at_level(logging.WARNING), listener:
        with pytest.raises(StoreUnavailableError):
            store.get("a/b", 1000)
        with pytest.raises(StoreUnavailableError), store.open("a/b") as stream:
            while stream.read(4):
                pass
        thread.join(5)
    assert "broken off" in caplog.text
