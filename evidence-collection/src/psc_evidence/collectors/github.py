"""GitHub: settings and results of one repository.

Never read: source code, texts of changes and comments, and the names or addresses of people. Whoever
approved a change is compared with its author by number and counted.
"""

from __future__ import annotations

from collections import Counter
from collections.abc import Mapping
from typing import Any, ClassVar

from psc_evidence.collectors.base import (
    Assignment,
    Findings,
    Reader,
    number,
    optional,
    record,
    records,
    require,
    text,
)
from psc_evidence.net.client import Answer, SafeClient, SourceError

API = "https://api.github.com"
CHANGES = 20
EXEMPT = "bypass_pull_request_allowances"
PAGE = 100
PEOPLE_PAGES = 10


def _repository(resource: str) -> list[str]:
    parts = resource.split("/")
    if len(parts) != 2:
        raise SourceError("not_found")
    return ["repos", *parts]


def _main_branch(client: SafeClient, resource: str) -> str:
    branch = record(require(client.get(_repository(resource)))).get("default_branch")
    if not isinstance(branch, str) or not branch:
        raise SourceError("unexpected_answer")
    return branch


def _more(answer: Answer) -> bool:
    return 'rel="next"' in answer.headers.get("link", "")


def _enabled(settings: Mapping[str, Any], name: str) -> bool:
    value = settings.get(name)
    return isinstance(value, dict) and value.get("enabled") is True


def _either(first: bool | None, second: bool | None) -> bool | None:
    """True if one of the two places says so; false only if both were read."""
    if first or second:
        return True
    return None if first is None or second is None else False


def _branch_protection(client: SafeClient, resource: str, findings: Findings) -> None:
    branch = _main_branch(client, resource)
    repository = _repository(resource)

    classic: dict[str, Any] | None = None
    answer = client.get([*repository, "branches", branch, "protection"])
    if answer.status == 404 and _message(answer) == "Branch not protected":
        classic = {}
    else:
        found = optional(answer, "branch protection settings", findings)
        classic = None if found is None else record(found)
    answer = client.get([*repository, "rules", "branches", branch], {"per_page": str(PAGE)})
    found = optional(answer, "rules of the repository", findings)
    rules = None if found is None else records(found)
    if classic is None and rules is None:
        return
    if rules is not None and _more(answer):
        findings.missing("more than 100 rules", "too_many")

    old: dict[str, Any] = {}
    if classic is not None:
        reviews = classic.get("required_pull_request_reviews")
        checks = classic.get("required_status_checks")
        old = {
            "review": isinstance(reviews, dict),
            "approvals": number(reviews.get("required_approving_review_count")) or 0
            if isinstance(reviews, dict)
            else 0,
            "checks": isinstance(checks, dict),
            "force": bool(classic) and not _enabled(classic, "allow_force_pushes"),
            "delete": bool(classic) and not _enabled(classic, "allow_deletions"),
            "signed": _enabled(classic, "required_signatures"),
        }
    new: dict[str, Any] = {}
    if rules is not None:
        kinds = {r.get("type"): r for r in rules}
        # Several sets of rules can apply at once; the strictest counts.
        asked = [record(r.get("parameters") or {}) for r in rules if r.get("type") == "pull_request"]
        new = {
            "review": "pull_request" in kinds,
            "approvals": max(
                (number(p.get("required_approving_review_count")) or 0 for p in asked), default=0
            ),
            "checks": "required_status_checks" in kinds,
            "force": "non_fast_forward" in kinds,
            "delete": "deletion" in kinds,
            "signed": "required_signatures" in kinds,
        }
    counts = [side["approvals"] for side in (old, new) if side]
    approvals = max(counts)
    # "Everybody" only if neither administrators nor named people, teams or programs are exempt.
    # Who may pass a newer rule is not part of the answer.
    everybody = None
    if old:
        may_pass = record(
            record((classic or {}).get("required_pull_request_reviews") or {}).get(EXEMPT) or {}
        )
        exempt = any(may_pass.get(kind) for kind in ("users", "teams", "apps"))
        everybody = old["approvals"] > 0 and _enabled(classic or {}, "enforce_admins") and not exempt
    if new and new["approvals"] > 0 and not everybody:
        findings.missing("who may pass the rules of the repository", "not_available")
    findings.data = {
        "branch": text(branch),
        "changesOnlyByRequest": _either(old.get("review"), new.get("review")),
        # A place that was not read could ask for more.
        "approvalsRequired": approvals if approvals or (old and new) else None,
        "approvalByOthersRequired": _either(
            everybody, (None if new["approvals"] > 0 else False) if new else None
        ),
        "checksRequired": _either(old.get("checks"), new.get("checks")),
        "forcePushForbidden": _either(old.get("force"), new.get("force")),
        "deletionForbidden": _either(old.get("delete"), new.get("delete")),
        "signaturesRequired": _either(old.get("signed"), new.get("signed")),
        "alsoForAdministrators": _enabled(classic, "enforce_admins") if classic else None,
    }


def _message(answer: Answer) -> str | None:
    try:
        value = answer.json()
    except SourceError:
        return None
    return value.get("message") if isinstance(value, dict) else None


def _merged_changes(client: SafeClient, resource: str, findings: Findings) -> None:
    branch = _main_branch(client, resource)
    repository = _repository(resource)
    query = {"state": "closed", "base": branch, "sort": "updated", "direction": "desc", "per_page": "100"}
    answer = client.get([*repository, "pulls"], query)
    listed = optional(answer, "merged changes", findings)
    if listed is None:
        return
    merged = [p for p in records(listed) if p.get("merged_at") and number(p.get("number")) is not None]
    merged.sort(key=lambda p: str(p["merged_at"]), reverse=True)
    if _more(answer):
        # The list is sorted by the last update, which is never before the merge: a change that is not on
        # this page was merged before the oldest update on it. Only then can a later merge be missing.
        oldest = min((str(p.get("updated_at") or "") for p in records(listed)), default="")
        if len(merged) < CHANGES or str(merged[CHANGES - 1]["merged_at"]) < oldest:
            findings.missing("closed changes before the latest 100", "too_many")
    changes: list[dict[str, Any]] = []
    for change in merged[:CHANGES]:
        answer = client.get([*repository, "pulls", str(change["number"]), "reviews"], {"per_page": str(PAGE)})
        reviews = optional(answer, f"reviews of change {change['number']}", findings)
        if reviews is None:
            continue
        if _more(answer):
            findings.missing(f"reviews of change {change['number']}", "too_many")
            continue
        author = record(change.get("user") or {}).get("id")
        if author is None:  # an account that is gone: nobody can say who approved whose change
            findings.missing(f"author of change {change['number']}", "unknown")
            continue
        head = record(change.get("head") or {}).get("sha")
        latest: dict[object, dict[str, Any]] = {}
        for review in records(reviews):  # oldest first
            person = record(review.get("user") or {}).get("id")
            if review.get("state") in ("APPROVED", "CHANGES_REQUESTED", "DISMISSED"):
                latest[person] = review
        approving = [
            r
            for person, r in latest.items()
            if r["state"] == "APPROVED" and person is not None and person != author
        ]
        changes.append(
            {
                "change": change["number"],
                "approvedByOthers": len(approving),
                "lastStateApproved": any(head and r.get("commit_id") == head for r in approving),
            }
        )
    if merged and not changes:
        return
    findings.data = {
        "branch": text(branch),
        "latestChanges": changes,
        "changesLookedAt": len(changes),
        "approvedByOthers": sum(1 for c in changes if c["approvedByOthers"]),
        # Approved counts only what was merged: more can be added after an approval.
        "withoutApproval": sum(1 for c in changes if not c["lastStateApproved"]) if changes else None,
    }


def _access(client: SafeClient, resource: str, findings: Findings) -> None:
    repository = _repository(resource)
    levels: Counter[str] = Counter()
    for page in range(1, PEOPLE_PAGES + 1):
        answer = client.get([*repository, "collaborators"], {"per_page": str(PAGE), "page": str(page)})
        people = optional(answer, "people with access", findings)
        if people is None:
            return
        levels.update(text(p.get("role_name"), 64) or "unknown" for p in records(people))
        if not _more(answer):
            break
    else:
        findings.missing(f"people after the first {PAGE * PEOPLE_PAGES}", "too_many")
    findings.data = {"peoplePerLevel": dict(levels), "people": levels.total()}


def _build_checks(client: SafeClient, resource: str, findings: Findings) -> None:
    branch = _main_branch(client, resource)
    commit = [*_repository(resource), "commits", branch]
    checks: list[dict[str, Any]] = []
    answer = client.get([*commit, "check-runs"], {"per_page": str(PAGE)})
    runs = optional(answer, "check runs", findings)
    if runs is not None:
        for run in records(record(runs).get("check_runs")):
            result = run.get("conclusion") or run.get("status")
            checks.append({"check": text(run.get("name")), "result": text(result, 64)})
        if _more(answer):
            findings.missing("more than 100 check runs", "too_many")
    answer = client.get([*commit, "status"], {"per_page": str(PAGE)})
    status = optional(answer, "status reports", findings)
    if status is not None:
        for entry in records(record(status).get("statuses")):
            checks.append({"check": text(entry.get("context")), "result": text(entry.get("state"), 64)})
        if _more(answer):
            findings.missing("more than 100 status reports", "too_many")
    if runs is None and status is None:
        return
    checks.sort(key=lambda c: (c["check"] or "", c["result"] or ""))
    findings.data = {"branch": text(branch), "checks": checks, "allSucceeded": _all_good(checks, findings)}


def _all_good(checks: list[dict[str, Any]], findings: Findings) -> bool | None:
    if any(c["result"] not in ("success", "neutral", "skipped") for c in checks):
        return False
    return None if findings.not_read or not checks else True


def _security_alerts(client: SafeClient, resource: str, findings: Findings) -> None:
    """Counts of open alerts. A scanner that is not switched on is not read; that is not "no alerts"."""
    repository = _repository(resource)
    sources: tuple[tuple[str, list[str], dict[str, str]], ...] = (
        ("code", ["code-scanning", "alerts"], {}),
        ("dependencies", ["dependabot", "alerts"], {}),
        # The found secrets themselves are left out by GitHub and never looked at here.
        ("secrets", ["secret-scanning", "alerts"], {"hide_secret": "true"}),
    )
    for name, path, extra in sources:
        answer = client.get([*repository, *path], {"state": "open", "per_page": str(PAGE), **extra})
        alerts = optional(answer, f"alerts about {name}", findings)
        if alerts is None:
            continue
        found = Counter(_severity(a) for a in records(alerts))
        findings.data[name] = {
            "open": found.total(),
            "bySeverity": dict(found),
            "complete": not _more(answer),
        }
        if _more(answer):
            findings.missing(f"more than 100 alerts about {name}", "too_many")


def _severity(alert: dict[str, Any]) -> str:
    rule = alert.get("rule")
    if isinstance(rule, dict):
        return text(rule.get("security_severity_level") or rule.get("severity"), 32) or "unknown"
    advisory = alert.get("security_advisory")
    if isinstance(advisory, dict):
        return text(advisory.get("severity"), 32) or "unknown"
    return "unknown"


class GitHub:
    provider: ClassVar[str] = "github"
    readers: ClassVar[Mapping[str, Reader]] = {
        "github.branch_protection": _branch_protection,
        "github.merged_changes": _merged_changes,
        "github.access": _access,
        "github.build_checks": _build_checks,
        "github.security_alerts": _security_alerts,
    }

    def client(self, job: Assignment, practice: frozenset[str]) -> SafeClient:
        if job.base_url != API and job.base_url not in practice:
            raise SourceError("address_forbidden")
        return SafeClient(
            job.base_url,
            f"Bearer {job.credential}",
            practice=practice,
            headers={"Accept": "application/vnd.github+json", "X-GitHub-Api-Version": "2022-11-28"},
        )

    def verify(self, client: SafeClient, resource: str) -> None:
        _main_branch(client, resource)
