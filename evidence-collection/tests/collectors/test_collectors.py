"""The conformance suite of FR-COL-02 for every collector, against the practice servers, and what each
collector makes of what it reads. Synthetic data only."""

from __future__ import annotations

import copy
import hashlib
import importlib.util
import json
import logging
import re
import threading
from collections.abc import Iterator, Mapping
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4

import pytest

from psc_evidence.collectors import service as program
from psc_evidence.collectors.base import Assignment, Collected, Collector, collect
from psc_evidence.collectors.github import GitHub
from psc_evidence.collectors.jenkins import Jenkins
from psc_evidence.collectors.service import CoreJobs, Service, form, practice_addresses
from psc_evidence.net.client import SourceError
from psc_evidence.pipeline.local_service import read_form
from psc_evidence.pipeline.ports import IntakeRefusedError, IntakeUnavailableError

REPO = Path(__file__).parents[3]
spec = importlib.util.spec_from_file_location("practice", REPO / "tools/local/practice/server.py")
assert spec is not None and spec.loader is not None
practice = importlib.util.module_from_spec(spec)
spec.loader.exec_module(practice)

ONE = str(UUID(int=1))


class Source:
    """A practice server, its collector and the requests it saw."""

    def __init__(self, collector: Collector, kind: Any, resource: str, credential: str) -> None:
        self.collector, self.resource, self.credential = collector, resource, credential
        self.seen: list[tuple[str, str]] = []
        seen = self.seen

        class Watched(kind):  # type: ignore[misc]
            def parse_request(self) -> bool:
                good = bool(super().parse_request())
                if good:
                    seen.append((self.command, self.path))
                return good

        self.server = practice.server(Watched, 0)
        self.data = self.server.RequestHandlerClass.data
        self.base = f"http://127.0.0.1:{self.server.server_address[1]}"
        self.practice = frozenset({self.base})
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def job(self, capability: str | None, **changes: str) -> Assignment:
        values = {"resource": self.resource, "credential": self.credential, **changes}
        return Assignment(
            self.collector.provider, self.base, values["resource"], capability, values["credential"]
        )

    def read(self, capability: str) -> dict[str, Any]:
        collected = collect(self.collector, self.job(capability), self.practice)
        assert collected is not None
        found: dict[str, Any] = json.loads(collected.content)
        assert collected.not_read == len(found["notRead"])
        return found


@pytest.fixture
def github() -> Iterator[Source]:
    source = Source(GitHub(), practice.GitHub, "demo-shop/payments", practice.GITHUB_TOKEN)
    yield source
    source.server.shutdown()
    source.server.server_close()


@pytest.fixture
def jenkins() -> Iterator[Source]:
    source = Source(Jenkins(), practice.Jenkins, "demo-shop", practice.JENKINS_LOGIN)
    yield source
    source.server.shutdown()
    source.server.server_close()


@pytest.fixture(params=["github", "jenkins"])
def source(request: pytest.FixtureRequest) -> Source:
    found: Source = request.getfixturevalue(request.param)
    return found


def fails(source: Source, job: Assignment) -> str:
    with pytest.raises(SourceError) as e:
        collect(source.collector, job, source.practice)
    return e.value.reason


# ---------- For every collector ----------


def test_connection_validation(source: Source) -> None:
    assert collect(source.collector, source.job(None), source.practice) is None
    assert fails(source, source.job(None, credential="wrong:wrong")) == "access_refused"
    assert fails(source, source.job(None, resource="demo-shop/nothing")) == "not_found"


def test_capabilities_are_the_ones_core_offers(source: Source) -> None:
    catalogue = (REPO / "backend/src/main/java/com/psc/core/connections/internal/Catalogue.java").read_text()
    known = set(re.findall(rf'"({source.collector.provider}\.[a-z_]+)"', catalogue))
    assert known == set(source.collector.readers)


def test_it_only_reads_and_nothing_it_must_not(source: Source) -> None:
    for capability in source.collector.readers:
        source.read(capability)
    assert source.seen
    for method, path in source.seen:
        assert method == "GET"
        assert not re.search(r"consoleText|config\.xml|/log|/contents|/git/|/actions/runs|/logs", path), path


def test_structured_versioned_and_the_same_again(source: Source) -> None:
    for capability in source.collector.readers:
        job = source.job(capability)
        first = collect(source.collector, job, source.practice)
        second = collect(source.collector, job, source.practice)
        assert first is not None and second is not None
        assert first.content == second.content
        found = json.loads(first.content)
        assert found["format"] == "psc-collected-1"
        assert found["collector"] == program.VERSION
        assert found["source"] == {
            "system": source.collector.provider,
            "resource": source.resource,
            "reads": capability,
        }
        assert found["practiceData"] is True


def test_no_credential_name_or_text_of_people(source: Source) -> None:
    for capability in source.collector.readers:
        collected = collect(source.collector, source.job(capability), source.practice)
        assert collected is not None
        content = collected.content.decode()
        for word in (source.credential, "invented-", "Looks good", "An invented change", "@"):
            assert word not in content
    assert source.credential not in repr(source.job(None))


def test_other_addresses_are_refused(source: Source) -> None:
    job = Assignment(source.collector.provider, source.base, source.resource, None, source.credential)
    with pytest.raises(SourceError, match="address_forbidden"):
        collect(source.collector, job, frozenset())
    if isinstance(source.collector, GitHub):
        other = Assignment("github", "https://github.example", source.resource, None, "x")
        with pytest.raises(SourceError, match="address_forbidden"):
            collect(source.collector, other, source.practice)


# ---------- GitHub ----------


def edit(source: Source, path: str, value: Any) -> None:
    source.data.github["demo-shop/payments"][path] = value


def refusal(status: int, message: str) -> dict[str, Any]:
    return {"status": status, "message": message}


def test_branch_protection(github: Source) -> None:
    found = github.read("github.branch_protection")
    assert found["notRead"] == []
    assert found["data"] == {
        "branch": "main",
        "changesOnlyByRequest": True,
        "approvalsRequired": 1,
        "approvalByOthersRequired": True,
        "checksRequired": True,
        "forcePushForbidden": True,
        "deletionForbidden": True,
        "signaturesRequired": False,
        "alsoForAdministrators": True,
    }


def test_no_protection_is_a_finding_and_no_permission_is_not(github: Source) -> None:
    edit(github, "branches/main/protection", refusal(404, "Branch not protected"))
    data = github.read("github.branch_protection")["data"]
    assert data["changesOnlyByRequest"] is False
    assert data["approvalsRequired"] == 0
    assert data["forcePushForbidden"] is False

    for answer in (refusal(404, "Not Found"), refusal(403, "Resource not accessible")):
        edit(github, "branches/main/protection", answer)
        found = github.read("github.branch_protection")
        assert found["data"]["changesOnlyByRequest"] is None
        assert found["data"]["approvalsRequired"] is None
        assert [n["part"] for n in found["notRead"]] == ["branch protection settings"]
    # The newer kind of rule alone can say yes.
    rule = {"type": "pull_request", "parameters": {"required_approving_review_count": 2}}
    looser = {"type": "pull_request", "parameters": {"required_approving_review_count": 1}}
    edit(github, "rules/branches/main", [rule, looser, {"type": "non_fast_forward"}])
    data = github.read("github.branch_protection")["data"]
    assert (data["changesOnlyByRequest"], data["approvalsRequired"]) == (True, 2)
    assert (data["forcePushForbidden"], data["deletionForbidden"]) == (True, None)

    edit(github, "rules/branches/main", refusal(403, "Upgrade"))
    assert fails(github, github.job("github.branch_protection")) == "access_refused"


def test_merged_changes(github: Source) -> None:
    data = github.read("github.merged_changes")["data"]
    assert (data["changesLookedAt"], data["approvedByOthers"], data["withoutApproval"]) == (3, 3, 0)
    review = copy.deepcopy(github.data.github["demo-shop/payments"]["pulls/12/reviews"][0])
    own = {**review, "user": {"id": 101}}
    withdrawn = {**review, "state": "DISMISSED"}
    older = {**review, "commit_id": "before"}
    nobody = {**review, "user": None}
    for reviews, approved, last in (
        ([own], 0, False),
        ([review, withdrawn], 0, False),
        ([older], 1, False),
        ([nobody], 0, False),
        ([review, {**review, "state": "COMMENTED"}], 1, True),
    ):
        edit(github, "pulls/12/reviews", reviews)
        change = github.read("github.merged_changes")["data"]["latestChanges"][-1:]
        by_number = {c["change"]: c for c in github.read("github.merged_changes")["data"]["latestChanges"]}
        assert change
        assert by_number[12] == {"change": 12, "approvedByOthers": approved, "lastStateApproved": last}


def test_approval_counts_only_for_what_was_merged(github: Source) -> None:
    older = {**github.data.github["demo-shop/payments"]["pulls/12/reviews"][0], "commit_id": "before"}
    edit(github, "pulls/12/reviews", [older])
    assert github.read("github.merged_changes")["data"]["withoutApproval"] == 1


def test_without_any_change_nothing_is_said_about_approval(github: Source) -> None:
    edit(github, "pulls", [])
    data = github.read("github.merged_changes")["data"]
    assert (data["changesLookedAt"], data["withoutApproval"]) == (0, None)


def test_approval_is_only_required_if_nobody_is_exempt(github: Source) -> None:
    protection = copy.deepcopy(github.data.github["demo-shop/payments"]["branches/main/protection"])
    for exempt, required in (({"users": [], "teams": []}, True), ({"apps": [{"slug": "robot"}]}, False)):
        protection["required_pull_request_reviews"]["bypass_pull_request_allowances"] = exempt
        edit(github, "branches/main/protection", protection)
        found = github.read("github.branch_protection")
        assert found["data"]["approvalByOthersRequired"] is required
        assert "robot" not in str(found)
    del protection["required_pull_request_reviews"]["bypass_pull_request_allowances"]
    protection["enforce_admins"] = {"enabled": False}
    edit(github, "branches/main/protection", protection)
    assert github.read("github.branch_protection")["data"]["approvalByOthersRequired"] is False
    rule = {"type": "pull_request", "parameters": {"required_approving_review_count": 2}}
    edit(github, "rules/branches/main", [rule])
    found = github.read("github.branch_protection")
    assert found["data"]["approvalByOthersRequired"] is None
    assert {"part": "who may pass the rules of the repository", "reason": "not_available"} in found["notRead"]


def test_reviews_that_cannot_be_read_do_not_count_as_missing(github: Source) -> None:
    edit(github, "pulls/12/reviews", refusal(403, "no"))
    found = github.read("github.merged_changes")
    assert found["data"]["changesLookedAt"] == 2
    assert found["data"]["withoutApproval"] == 0
    assert found["notRead"] == [{"part": "reviews of change 12", "reason": "no_permission"}]


def test_changes_without_a_known_author_are_not_counted_as_unapproved(github: Source) -> None:
    pulls = copy.deepcopy(github.data.github["demo-shop/payments"]["pulls"])
    next(p for p in pulls if p["number"] == 12)["user"] = None
    edit(github, "pulls", pulls)
    found = github.read("github.merged_changes")
    assert (found["data"]["changesLookedAt"], found["data"]["withoutApproval"]) == (2, 0)
    assert found["notRead"] == [{"part": "author of change 12", "reason": "unknown"}]


def test_more_closed_changes_than_looked_at_are_named(github: Source) -> None:
    """GitHub sorts by the last update: a change that is not on the page was not merged after it."""
    pull = copy.deepcopy(github.data.github["demo-shop/payments"]["pulls"][0])
    recent = {**pull, "updated_at": "2026-12-13T11:00:00Z"}
    commented = {**pull, "merged_at": "2025-01-01T10:00:00Z", "updated_at": "2026-12-20T10:00:00Z"}
    for pulls, missing in (
        ([recent] * 99 + [{**recent, "updated_at": "2026-01-01T10:00:00Z"}] * 2, False),
        ([commented] * 101, True),
        ([{**recent, "merged_at": None}] * 101, True),
    ):
        edit(github, "pulls", pulls)
        parts = [n["part"] for n in github.read("github.merged_changes")["notRead"]]
        assert ("closed changes before the latest 100" in parts) is missing


def test_access_counts_all_pages(github: Source) -> None:
    assert github.read("github.access")["data"] == {
        "peoplePerLevel": {"admin": 1, "maintain": 1, "write": 2},
        "people": 4,
    }
    edit(github, "collaborators", [{"id": i, "role_name": "read"} for i in range(250)])
    assert github.read("github.access")["data"]["people"] == 250


def test_build_checks(github: Source) -> None:
    data = github.read("github.build_checks")["data"]
    assert data["allSucceeded"] is True
    assert {c["check"] for c in data["checks"]} == {"unit-tests", "code-scan", "jenkins/build"}
    edit(github, "commits/main/status", refusal(403, "no"))
    assert github.read("github.build_checks")["data"]["allSucceeded"] is None
    running = {"check_runs": [{"name": "x", "status": "in_progress", "conclusion": None}]}
    edit(github, "commits/main/check-runs", running)
    assert github.read("github.build_checks")["data"]["allSucceeded"] is False


def test_a_scanner_that_is_off_is_not_read(github: Source) -> None:
    found = github.read("github.security_alerts")
    assert found["data"]["dependencies"]["bySeverity"] == {"high": 1, "low": 1}
    assert found["data"]["code"]["bySeverity"] == {"medium": 1}
    assert "secrets" not in found["data"]
    assert found["notRead"] == [{"part": "alerts about secrets", "reason": "not_available"}]
    alert = {"number": 1, "secret_type": "token", "secret": "invented-found-secret"}
    edit(github, "secret-scanning/alerts", [alert] * 101)
    github.seen.clear()
    found = github.read("github.security_alerts")
    assert found["data"]["secrets"] == {"open": 100, "bySeverity": {"unknown": 100}, "complete": False}
    assert "invented-found-secret" not in json.dumps(found)
    assert any("hide_secret=true" in path for _, path in github.seen)


@pytest.mark.parametrize(
    ("status", "message", "reason"),
    [(429, "x", "rate_limited"), (500, "x", "source_unavailable"), (401, "x", "access_refused")],
)
def test_what_passes_ends_the_job(github: Source, status: int, message: str, reason: str) -> None:
    edit(github, "branches/main/protection", refusal(status, message))
    assert fails(github, github.job("github.branch_protection")) == reason


@pytest.mark.parametrize("value", [["x"], "x", 5, None, {"default_branch": 5}])
def test_an_unexpected_answer_is_no_evidence(github: Source, value: Any) -> None:
    edit(github, "", value)
    assert fails(github, github.job("github.branch_protection")) in ("unexpected_answer", "not_found")


# ---------- Jenkins ----------


def test_jobs(jenkins: Source) -> None:
    jobs = {j["job"]: j for j in jenkins.read("jenkins.jobs")["data"]["jobs"]}
    assert jobs["build"]["lastRunEnded"] == "SUCCESS"
    assert jobs["nightly-scan"]["lastRunEnded"] == "UNSTABLE"
    assert jobs["old-deploy"] == {
        "job": "old-deploy", "switchedOff": True, "lastRun": None, "lastRunEnded": None, "lastRunDay": None,
    }  # fmt: skip


def test_steps_and_folders(jenkins: Source) -> None:
    folder = jenkins.data.jenkins["/job/demo-shop/api/json"]["jobs"]
    folder.append({"name": "team", "_class": "com.cloudbees.hudson.plugins.folder.Folder"})
    del jenkins.data.jenkins["/job/demo-shop/job/nightly-scan/lastCompletedBuild/wfapi/describe"]
    found = jenkins.read("jenkins.steps")
    steps = {j["job"]: [s["step"] for s in j["steps"]] for j in found["data"]["jobs"]}
    assert "Static analysis" in steps["build"]
    assert "nightly-scan" not in steps
    assert found["notRead"] == [
        {"part": "folder team", "reason": "connect_it_separately"},
        {"part": "steps of nightly-scan", "reason": "not_available"},
    ]


# ---------- The program ----------


class Core:
    def __init__(self, job: Assignment, unavailable: int = 0) -> None:
        self.job: Assignment | None = job
        self.unavailable = unavailable
        self.calls: list[tuple[str, Any]] = []
        self.fields: Mapping[str, str] | None = {"key": "a/b/c"}
        self.refuse = False

    def claim(self) -> tuple[UUID, UUID, Assignment] | None:
        job, self.job = self.job, None
        return None if job is None else (uuid4(), uuid4(), job)

    def _call(self, name: str, value: Any = None) -> None:
        if self.unavailable:
            self.unavailable -= 1
            raise IntakeUnavailableError("x")
        if self.refuse:
            raise IntakeRefusedError("JOB_ENDED")
        self.calls.append((name, value))

    def result(self, job: UUID, lease: UUID, collected: Collected) -> Mapping[str, str] | None:
        self._call("result", hashlib.sha256(collected.content).hexdigest())
        return self.fields

    def checked(self, job: UUID, lease: UUID) -> None:
        self._call("checked")

    def failed(self, job: UUID, lease: UUID, reason: str) -> None:
        self._call("failed", reason)


def run(core: Core, source: Source, upload: Any = lambda fields, content: True) -> list[tuple[str, Any]]:
    service = Service(core, upload, source.practice, pause=lambda s: None)  # type: ignore[arg-type]
    assert service.work()
    assert not service.work()
    return core.calls


def test_a_job_is_reported_with_the_checksum_of_what_is_sent(github: Source) -> None:
    sent: list[bytes] = []
    core = Core(github.job("github.access"), unavailable=2)
    calls = run(core, github, lambda fields, content: sent.append(content) or True)
    assert calls == [("result", hashlib.sha256(sent[0]).hexdigest())]


def test_ends_of_a_job(github: Source, caplog: pytest.LogCaptureFixture) -> None:
    caplog.set_level(logging.DEBUG)
    assert run(Core(github.job(None)), github) == [("checked", None)]
    assert run(Core(github.job(None, credential="wrong-token-x")), github) == [("failed", "access_refused")]
    never = Core(github.job("github.access"))
    assert run(never, github, lambda f, c: False)[-1] == ("failed", "upload_failed")
    unwanted = Core(github.job("github.access"))
    unwanted.fields = None

    def no_upload(fields: Mapping[str, str], content: bytes) -> bool:
        raise AssertionError("sent")

    assert len(run(unwanted, github, no_upload)) == 1
    ended = Core(github.job("github.access"))
    ended.refuse = True
    assert run(ended, github) == []
    unknown = Assignment("other", github.base, "a/b", None, github.credential)
    assert run(Core(unknown), github) == [("failed", "internal_error")]

    def explodes(fields: Mapping[str, str], content: bytes) -> bool:
        raise RuntimeError(github.credential)

    assert run(Core(github.job("github.access")), github, explodes)[-1] == ("failed", "internal_error")
    assert github.credential not in caplog.text
    assert "wrong-token-x" not in caplog.text


def test_the_form_is_what_the_receiver_reads() -> None:
    kind, body = form({"key": "a/b/c", "x-psc-expires": "1"}, b'{"a":1}\r\n--')
    assert read_form(kind, body) == ({"key": "a/b/c", "x-psc-expires": "1"}, b'{"a":1}\r\n--')
    with pytest.raises(ValueError, match="form field"):
        form({"key": "a\r\nb"}, b"")


def test_practice_servers_are_for_development_only() -> None:
    address = "http://127.0.0.1:8091"
    assert practice_addresses("local", [address]) == {address}
    assert practice_addresses("prod", []) == frozenset()
    for profile, addresses in (
        ("prod", [address]),
        ("staging", [address]),
        ("local", ["http://10.0.0.1:80"]),
        ("local", ["http://127.0.0.1:80/x"]),
        ("local", ["https://customer.example"]),
    ):
        with pytest.raises(SystemExit):
            practice_addresses(profile, addresses)
    with pytest.raises(SystemExit):
        program.main(["--profile", "prod", "--tls", "/nowhere"])


@pytest.mark.parametrize(
    "answer",
    [{"jobId": "x"}, {"jobId": ONE, "lease": ONE, "assignment": None}, {"jobId": 5}],
)
def test_a_malformed_job_is_not_run(answer: dict[str, Any], monkeypatch: pytest.MonkeyPatch) -> None:
    jobs = CoreJobs.__new__(CoreJobs)
    monkeypatch.setattr(jobs, "_send", lambda path, body: answer)
    with pytest.raises(IntakeUnavailableError):
        jobs.claim()
