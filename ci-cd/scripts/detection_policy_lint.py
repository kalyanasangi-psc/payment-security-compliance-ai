#!/usr/bin/env python3
"""Linter for the alarms on the organisation's CloudTrail record and the policies of its trail (ADR-0013 amendment 2).

Checks the reviewed files under infrastructure/policies/detection:

- alarms.json: the form of every rule, AWS's limits on filters, and that nothing falls between two chairs. Every
  call that an organisation rule guards (scp_policy_lint.py and the tenant-key guard), and every call that a row
  of ALARMS.md names for one of these alarms, must be seen by a rule or stand in notCovered of the manifest with a reason;
- the policies must consist of exactly the statements written here;
- security-hub.json must hold the decided checks, those switched off with a reason, and security-hub-plan.json the plan
  without charge, because AWS takes the paid one where none is named;
- guardduty.json must name every protection that AWS lists, because AWS switches on what nobody names, and the
  message of an alarm may hold only the approved fields.

filter_pattern() builds the text of a filter from its rule, apart from the module's own code;
detection_render_check.py compares the two. Only a test account shows what AWS makes of them, and whether a call
appears in CloudTrail under this name. Standard library only.
Usage: detection_policy_lint.py [policy-dir]   (default: infrastructure/policies/detection)
"""

from __future__ import annotations

import json
import re
import sys
from fnmatch import fnmatchcase
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

import kms_policy_lint as kms  # noqa: E402
import scp_policy_lint as scp  # noqa: E402

DEFAULT_DIR = kms.ROOT / "infrastructure" / "policies" / "detection"
ALARMS = kms.ROOT / "documentation" / "operations" / "ALARMS.md"
GEOGRAPHIES = kms.ROOT / "infrastructure" / "policies" / "geographies.json"
# AWS's limits: characters of a filter; filters, and filters with a regular expression, of a log group.
MAX_PATTERN, MAX_FILTERS, MAX_REGEX = 1024, 100, 5
# AWS switches these on in every account; from any other a trail would miss accounts.
DEFAULT_REGIONS = {
    *("ap-northeast-1", "ap-northeast-2", "ap-northeast-3", "ap-south-1", "ap-southeast-1", "ap-southeast-2"),
    *("ca-central-1", "eu-central-1", "eu-north-1", "eu-west-1", "eu-west-2", "eu-west-3", "sa-east-1"),
    *("us-east-1", "us-east-2", "us-west-1", "us-west-2"),
}
# What AWS lists (read on 2026-12-26), kept for the tests of the organisation rules.
AWS_ACTIONS = json.loads((Path(__file__).parent / "tests" / "data" / "aws_actions.json").read_text(encoding="utf-8"))["actions"]
READING = re.compile(r"BatchCheck|BatchGet|Describe|Get|List|Validate")
# None may go. One with a letter shares the row of ALARMS.md and has a message of its own.
ALARM_IDS = {
    *("C-01", "C-01b", "C-02", "C-03", "C-04", "C-05", "C-06", "C-07", "C-11", "C-12", "C-13", "C-14", "C-15", "C-16"),
    *("S-03", "S-03b", "S-07", "D-09", "D-10"),
}
MEMBERS = {"source", "names", "changes", "is", "not", "others_than", "absent"}
FIELD = re.compile(r"[a-zA-Z]+(\.[a-zA-Z]+)*")
NAME = re.compile(r"[A-Z][A-Za-z0-9]+\*?")
VALUE = re.compile(r"\*?[\w.:/${}!-]+\*?|%[][\\^\w-]+%")
ISSUER = "userIdentity.sessionContext.sessionIssuer"

OUR_TRAIL = {"StringEquals": {"aws:SourceArn": "${trail_arn}", "aws:SourceAccount": "${management_account_id}"}}
STREAMS = "arn:aws:logs:${trail_region}:${management_account_id}:log-group:${log_group}:log-stream:"
STATEMENTS: dict[str, dict[str, Any]] = {
    "trail-role-trust": {
        "Sid": "OurTrail",
        "Effect": "Allow",
        "Principal": {"Service": "cloudtrail.amazonaws.com"},
        "Action": "sts:AssumeRole",
        "Condition": OUR_TRAIL,
    },
    "trail-role-permissions": {
        "Sid": "WriteTheTrail",
        "Effect": "Allow",
        "Action": ["logs:CreateLogStream", "logs:PutLogEvents"],
        # The management account's own streams, and those of the other accounts.
        "Resource": [STREAMS + "${management_account_id}_CloudTrail_${trail_region}*", STREAMS + "${organization_id}_*"],
    },
    "topic": {
        "Sid": "OurAlarms",
        "Effect": "Allow",
        "Principal": {"Service": "cloudwatch.amazonaws.com"},
        "Action": "sns:Publish",
        "Resource": "${topic_arn}",
        "Condition": {
            "StringEquals": {"aws:SourceAccount": "${management_account_id}"},
            "ArnLike": {"aws:SourceArn": "arn:aws:cloudwatch:${trail_region}:${management_account_id}:alarm:psc-trail-*"},
        },
    },
}
# GuardDuty (ADR-0013 amendment 3).
STATEMENTS |= {
    "findings-topic": {
        "Sid": "OurFindings",
        "Effect": "Allow",
        "Principal": {"Service": "events.amazonaws.com"},
        "Action": "sns:Publish",
        "Resource": "${topic_arn}",
        "Condition": {"StringEquals": {"aws:SourceAccount": "${security_account_id}"}},
    },
    "forwarder-role-trust": {
        "Sid": "OurRule",
        "Effect": "Allow",
        "Principal": {"Service": "events.amazonaws.com"},
        "Action": "sts:AssumeRole",
        "Condition": {
            "StringEquals": {"aws:SourceAccount": "${security_account_id}"},
            "ArnLike": {"aws:SourceArn": "arn:aws:events:*:${security_account_id}:rule/psc-findings-forward"},
        },
    },
    "forwarder-role-permissions": {
        "Sid": "ToTheHomeRegion",
        "Effect": "Allow",
        "Action": "events:PutEvents",
        "Resource": "arn:aws:events:${home_region}:${security_account_id}:event-bus/default",
    },
}
CLOSED_TO_CHILDREN = {"@@operators_allowed_for_child_policies": ["@@none"]}
AI_OPT_OUT = {
    "services": CLOSED_TO_CHILDREN
    | {"default": CLOSED_TO_CHILDREN | {"opt_out_policy": CLOSED_TO_CHILDREN | {"@@assign": "optOut"}}}
}
# Every optional protection that AWS lists (API_DetectorFeatureConfiguration, read on 2026-12-27), and whether the
# approved decision switches it on. AWS switches on what nobody names. EKS_RUNTIME_MONITORING is the older form of
# RUNTIME_MONITORING; AWS refuses a request that names both.
PROTECTIONS: dict[str, dict[str, Any]] = {
    "S3_DATA_EVENTS": {"on": True},
    "EKS_AUDIT_LOGS": {"on": True},
    "RDS_LOGIN_EVENTS": {"on": True, "parts": {"RDS_DATA_RISK": False}},
    "LAMBDA_NETWORK_LOGS": {"on": True},
    "EBS_MALWARE_PROTECTION": {"on": False},
    "RUNTIME_MONITORING": {
        "on": False,
        "parts": {"EC2_AGENT_MANAGEMENT": False, "ECS_FARGATE_AGENT_MANAGEMENT": False, "EKS_ADDON_MANAGEMENT": False},
    },
    "AI_PROTECTION": {"on": False},
    "AI_ANALYST": {"on": False, "detectorOnly": True},
}
MINIMUM_SEVERITY = 7
MESSAGE_PATHS = {
    "account": "$.detail.accountId",
    "finding": "$.detail.id",
    "region": "$.detail.region",
    "severity": "$.detail.severity",
    "time": "$.detail.updatedAt",
    "type": "$.detail.type",
}

HUB_PLAN = {
    "securityhub": CLOSED_TO_CHILDREN
    | {
        "enable_in_regions": CLOSED_TO_CHILDREN | {"@@assign": ["${regions}"]},
        "disable_in_regions": CLOSED_TO_CHILDREN | {"@@assign": []},
        # "securityhub" is the plan without charge, "securityhub_essentials" the paid one.
        "hub_configurations": CLOSED_TO_CHILDREN
        | {"default": CLOSED_TO_CHILDREN | {"pricing_plan": CLOSED_TO_CHILDREN | {"@@assign": "securityhub"}}},
    }
}
# The checks of Security Hub, as decided (ADR-0013 amendment 4).
HUB: dict[str, Any] = {
    "standards": ["aws-foundational-security-best-practices/v/1.0.0", "pci-dss/v/4.0.1"],
    "globalRegion": "us-east-1",
    "severity": "CRITICAL",
}
SWITCHED_OFF = {
    *("CloudTrail.2", "KMS.5"),
    *("GuardDuty.7", "GuardDuty.8", "GuardDuty.11", "GuardDuty.12", "GuardDuty.13"),
}
HUB_PATHS = {
    "account": "$.detail.findings[0].AwsAccountId",
    "check": "$.detail.findings[0].Compliance.SecurityControlId",
    "region": "$.detail.findings[0].Region",
    "severity": "$.detail.findings[0].Severity.Label",
    "time": "$.detail.findings[0].UpdatedAt",
}


def together(terms: list[str], word: str) -> str:
    return terms[0] if len(terms) == 1 else f"({f' {word} '.join(terms)})"


def filter_pattern(rule: dict[str, Any]) -> str:
    """The CloudWatch filter of a rule."""

    def literal(value: str) -> str:
        return value if value[0] == value[-1] == "%" else f'"{value}"'

    parts = [f'($.eventSource = "{rule["source"]}")'] if "source" in rule else []
    if "names" in rule:
        parts.append(together([f'($.eventName = "{name}")' for name in rule["names"]], "||"))
    if rule.get("changes"):
        parts.append("(($.readOnly NOT EXISTS) || ($.readOnly IS FALSE))")
    if "others_than" in rule:
        # A user of the same name can have a session too, so the name alone would not do.
        names = together([f'($.{ISSUER}.userName != "{name}")' for name in rule["others_than"]], "&&")
        parts.append(together([f"($.{ISSUER}.type NOT EXISTS)", f'($.{ISSUER}.type != "Role")', names], "||"))
    for field, values in sorted(rule.get("is", {}).items()):
        parts.append(together([f"($.{field} = {literal(value)})" for value in values], "||"))
    for field, values in sorted(rule.get("not", {}).items()):
        differs = together([f'($.{field} != "{value}")' for value in values], "&&")
        parts.append(together([f"($.{field} NOT EXISTS)", differs], "||"))
    parts += [f"($.{field} NOT EXISTS)" for field in sorted(rule.get("absent", []))]
    return f"{{ {' && '.join(parts)} }}"


def filters(alarms: dict[str, Any]) -> dict[str, str]:
    return {
        f"{alarm}-{number:02d}": filter_pattern(rule)
        for alarm, body in alarms.items()
        for number, rule in enumerate(body["rules"], 1)
    }


def check_rule(rule: Any) -> list[str]:
    if not isinstance(rule, dict) or not rule or set(rule) - MEMBERS:
        return [f"members must be among {sorted(MEMBERS)}"]
    lists = {key: rule[key] for key in ("names", "others_than", "absent") if key in rule}
    maps = {key: rule[key] for key in ("is", "not") if key in rule}
    lists |= {f"{key} {field}": values for key, body in maps.items() for field, values in body.items()}
    errors = [
        f"{key} must be a sorted list without repetition"
        for key, values in lists.items()
        if not isinstance(values, list) or not values or values != sorted(set(values))
    ]
    if errors:
        return errors
    if rule.get("changes", True) is not True:
        errors.append("changes can only be true")
    if "source" in rule and not re.fullmatch(r"[a-z0-9-]+\.amazonaws\.com", rule["source"]):
        errors.append("source is not an AWS service")
    errors += [f"{name}: not the name of a call" for name in rule.get("names", []) if not NAME.fullmatch(name)]
    errors += [f"{name}: not a role of ours" for name in rule.get("others_than", []) if not re.fullmatch(r"psc-[a-z-]+", name)]
    fields = [*rule.get("absent", []), *(field for body in maps.values() for field in body)]
    errors += [f"{field}: not a field" for field in fields if not FIELD.fullmatch(field)]
    errors += [
        f"{v}: not a value" for body in maps.values() for values in body.values() for v in values if not VALUE.fullmatch(v)
    ]
    # In a negated value a star could except more than meant.
    errors += [f"{v}: an exception must be exact" for vs in rule.get("not", {}).values() for v in vs if "*" in v or "%" in v]
    return errors


def names_call(rule: dict[str, Any], source: str | None, call: str) -> bool:
    """Whether a rule sees a changing call of exactly this name, for at least some callers and resources."""
    if source and rule.get("source", source) != source:
        return False
    if "names" not in rule and ("source" not in rule or not source):
        return False  # a rule for everything, such as every refused call, says nothing about this one
    if "requestParameters.roleName" in rule.get("is", {}):
        # It sees only calls that name a role of ours, and passing a role on is no call.
        if call == "PassRole" or "Provider" in call or "Workload" in call or "Role" not in call:
            return False
    if call in rule.get("not", {}).get("eventName", []):
        return False
    return "names" not in rule or any(fnmatchcase(call, name) for name in rule["names"])


# The one exception for an account: where the organisation rule allows this call, it is daily work. In the management
# account, which no organisation rule binds, this alarm is the only guard, so the rule must be exactly this.
FINDINGS_CHANGED = {
    "source": "securityhub.amazonaws.com",
    "names": ["BatchUpdateFindings*"],
    "not": {"recipientAccountId": ["${security_account_id}"]},
}


def sees_guarded(rule: dict[str, Any], action: str, archive_only: bool) -> bool:
    """The same for a call that an organisation rule guards, wherever that rule applies. A rule with a condition
    does not count, except the conditions named here: they are what the organisation rule says too."""
    service, call = action.split(":")
    accounts = rule.get("is", {}).get("recipientAccountId")
    conditions = set(rule.get("is", {})) - {"recipientAccountId", "requestParameters.roleName"}
    if action == "sts:AssumeRole":
        conditions -= {"requestParameters.roleArn"}
    if action == "secretsmanager:GetSecretValue" and rule.get("is", {}).get("requestParameters.secretId") == ["*rds!*"]:
        conditions -= {"requestParameters.secretId"}  # the rule guards only the secrets of databases
    if action == "securityhub:BatchUpdateFindings" and "recipientAccountId" in rule.get("not", {}):
        return rule == FINDINGS_CHANGED
    if conditions or rule.get("absent") or set(rule.get("not", {})) - {"eventName", "eventCategory", "userIdentity.invokedBy"}:
        return False
    if accounts and not (archive_only and accounts == ["${log_archive_account_id}"]):
        return False
    return names_call(rule, f"{service}.amazonaws.com", call)


def names_documented(rule: dict[str, Any], call: str) -> bool:
    """The same for a name in ALARMS.md, which does not say its service. A rule for every change of a service sees the
    calls that AWS lists for it; those on buckets and objects have other names in CloudTrail than in that list."""
    if "names" in rule:
        return names_call(rule, None, call)
    if "source" not in rule or not names_call(rule, rule["source"], call):
        return False
    service = rule["source"].split(".")[0]
    return call in AWS_ACTIONS[service] or (service == "s3" and ("Bucket" in call or "Object" in call))


def expand(actions: set[str]) -> set[str]:
    """Every changing call that AWS lists for these actions. A pattern that fits none is kept without its star."""
    found = set()
    for action in actions:
        service, _, name = action.partition(":")
        known = [call for call in AWS_ACTIONS.get(service, []) if fnmatchcase(call, name) and not READING.match(call)]
        # IAM's patterns stand for changes to roles; users and groups have none of ours.
        known = [call for call in known if service != "iam" or "*" not in name or "Role" in call or "Provider" in call]
        found |= {f"{service}:{call}" for call in known} or {action.rstrip("*")}
    return found


def guarded_calls() -> dict[str, bool]:
    """service:Call of everything that an organisation rule denies, the tenant-key guard included. True: only in the
    log-archive account."""
    guard = kms.load((kms.DEFAULT_DIR / "scp-tenant-key-guard.json").read_text(encoding="utf-8"))
    everywhere = {a for statement in guard["Statement"] for a in kms.as_list(statement.get("Action"))}
    archive = set()
    for name, (policy, _) in scp.POLICIES.items():
        actions = {a for statement in policy() for a in kms.as_list(statement["Action"])}
        if name == "log-archive":
            archive = actions
        else:
            everywhere |= actions
    wide = expand(everywhere)
    return {action: action not in wide for action in wide | expand(archive)}


# Rows of ALARMS.md that an alarm carries besides its own.
ALSO = {"C-11": ["S-02"]}
NOT_CALLS = {"AccessDenied", "OrganizationAccountAccessRole"}


def documented_calls(text: str, alarm: str) -> set[str]:
    """The calls that the rows of ALARMS.md name for an alarm."""
    rows = [re.search(rf"^\| {row} \|(.*)$", text, re.M) for row in [alarm, *ALSO.get(alarm, [])]]
    if not all(rows):
        return {"without a row in ALARMS.md"}
    return {call for row in rows if row for call in re.findall(r"`([A-Z][a-z]+[A-Z][A-Za-z]+)`", row.group(1))} - NOT_CALLS


def coverage(alarms: dict[str, Any], uncovered: dict[str, str], text: str) -> list[str]:
    rules = [rule for body in alarms.values() for rule in body["rules"]]
    missing = {a for a, archive_only in guarded_calls().items() if not any(sees_guarded(rule, a, archive_only) for rule in rules)}
    # C-01 and C-01b share the row of C-01.
    for row in sorted({alarm[:4] for alarm in alarms}):
        own = [rule for alarm, body in alarms.items() if alarm[:4] == row for rule in body["rules"]]
        missing |= {f"{row} {call}" for call in documented_calls(text, row) if not any(names_documented(r, call) for r in own)}
    errors = [f"{name}: seen by no alarm and not in notCovered" for name in sorted(missing - set(uncovered))]
    errors += [f"notCovered: {name} is covered, or nobody asks for it" for name in sorted(set(uncovered) - missing)]
    return errors + [f"notCovered: {name} has no reason" for name, reason in uncovered.items() if len(reason) < 20]


def check_alarms(document: dict[str, Any], uncovered: dict[str, str], text: str) -> list[str]:
    alarms = document.get("alarms")
    if set(document) != {"about", "alarms"} or not isinstance(alarms, dict) or not alarms:
        return ["must hold about and alarms"]
    errors = [] if set(alarms) == ALARM_IDS else [f"the alarms must be {sorted(ALARM_IDS)}"]
    for alarm, body in alarms.items():
        if set(body) != {"title", "rules"} or not body["rules"]:
            errors.append(f"{alarm}: needs an ID of ALARMS.md, rules and a title")
            continue
        errors += [f"{alarm} rule {i}: {e}" for i, rule in enumerate(body["rules"], 1) for e in check_rule(rule)]
    if errors:
        return errors
    patterns = filters(alarms)
    errors += [
        f"{name}: {len(p)} characters, more than AWS's {MAX_PATTERN}" for name, p in patterns.items() if len(p) > MAX_PATTERN
    ]
    if len(patterns) > MAX_FILTERS or sum("= %" in p for p in patterns.values()) > MAX_REGEX:
        errors.append("more filters than AWS allows for one log group")
    errors += [f"{name}: more than two regular expressions" for name, p in patterns.items() if p.count("= %") > 2]
    return errors + coverage(alarms, uncovered, text)


def check_guardduty(document: Any) -> list[str]:
    if not isinstance(document, dict) or set(document) != {"about", "regions", "protections", "minimumSeverity", "message"}:
        return ["must hold about, regions, protections, minimumSeverity and message"]
    errors = []
    if document["regions"] != sorted(DEFAULT_REGIONS):
        errors.append("regions must be all that AWS enables by default, sorted")
    decided = {name: {k: v for k, v in body.items() if k != "why"} for name, body in document["protections"].items()}
    # Compared as text: in Python true equals 1.
    if json.dumps(decided, sort_keys=True) != json.dumps(PROTECTIONS, sort_keys=True):
        errors.append("protections must be exactly AWS's list, switched as decided")
    errors += [f"{name}: no reason" for name, body in document["protections"].items() if len(body.get("why", "")) < 20]
    if document["minimumSeverity"] != MINIMUM_SEVERITY:
        errors.append(f"minimumSeverity must be {MINIMUM_SEVERITY}")
    return errors + check_message(document["message"], MESSAGE_PATHS)


def check_message(message: Any, paths: dict[str, str]) -> list[str]:
    if set(message) != {"paths", "text"} or message["paths"] != paths:
        return ["message: only the approved fields may leave the account"]
    if set(re.findall(r"<(\w+)>", message["text"])) != set(paths) or not re.fullmatch(r"[\w<>,.:/ -]+", message["text"]):
        return ["message: the text must use each field, in plain characters"]
    return []


def check_security_hub(document: Any) -> list[str]:
    if not isinstance(document, dict) or set(document) != {"about", "switchedOff", "message", *HUB}:
        return [f"must hold about, switchedOff, message and {sorted(HUB)}"]
    errors = [f"{key} must be {value}" for key, value in HUB.items() if document[key] != value]
    if set(document["switchedOff"]) != SWITCHED_OFF:
        errors.append(f"switchedOff must be {sorted(SWITCHED_OFF)}")
    errors += [f"{name}: no reason" for name, why in document["switchedOff"].items() if len(why) < 20]
    return errors + check_message(document["message"], HUB_PATHS)


def lint(policy_dir: Path) -> list[str]:
    files = {p.name for p in policy_dir.glob("*.json")}
    wanted = {"manifest.json", "alarms.json", "guardduty.json", "ai-opt-out.json", "security-hub.json"}
    wanted |= {"security-hub-plan.json", *(f"{name}.json" for name in STATEMENTS)}
    if files != wanted:
        return [f"the files must be {sorted(wanted)}, found {sorted(files)}"]
    try:
        manifest = kms.load((policy_dir / "manifest.json").read_text(encoding="utf-8"))
        texts = {
            name: (policy_dir / f"{name}.json").read_text(encoding="utf-8")
            for name in ("alarms", "ai-opt-out", "security-hub-plan", *STATEMENTS)
        }
        documents = {name: kms.load(text) for name, text in texts.items()}
        guardduty = kms.load((policy_dir / "guardduty.json").read_text(encoding="utf-8"))
        security_hub = kms.load((policy_dir / "security-hub.json").read_text(encoding="utf-8"))
    except kms.LintError as error:
        return [str(error)]
    problems = []
    if manifest["policies"] != {name: sorted(set(kms.PLACEHOLDER.findall(text))) for name, text in sorted(texts.items())}:
        problems.append("manifest: policies and their placeholders differ from the files")
    approved = {r for regions in json.loads(GEOGRAPHIES.read_text(encoding="utf-8"))["geographies"].values() for r in regions}
    if set(manifest["homeRegions"]) != approved & DEFAULT_REGIONS:
        problems.append("manifest: homeRegions must be the approved regions that AWS switches on by default")
    for name, statement in STATEMENTS.items():
        if documents[name] != {"Version": "2012-10-17", "Statement": [statement]}:
            problems.append(f"{name}: not exactly the statement this policy must have")
    if documents["ai-opt-out"] != AI_OPT_OUT:
        problems.append("ai-opt-out: not exactly the refusal for every service")
    if documents["security-hub-plan"] != HUB_PLAN:
        problems.append("security-hub-plan: not exactly the plan without charge, closed to other policies")
    problems += [f"guardduty: {problem}" for problem in check_guardduty(guardduty)]
    problems += [f"security-hub: {problem}" for problem in check_security_hub(security_hub)]
    alarms = check_alarms(documents["alarms"], manifest["notCovered"], ALARMS.read_text(encoding="utf-8"))
    return problems + [f"alarms: {problem}" for problem in alarms]


def main(argv: list[str]) -> int:
    directory = Path(argv[1]) if len(argv) > 1 else DEFAULT_DIR
    problems = lint(directory)
    for problem in problems:
        print(f"detection-policy: {problem}", file=sys.stderr)
    if problems:
        return 1
    alarms = json.loads((directory / "alarms.json").read_text(encoding="utf-8"))["alarms"]
    count = f"{len(alarms)} alarms with {len(filters(alarms))} filters"
    print(f"detection-policy: {count}, {len(STATEMENTS) + 2} policies, GuardDuty and Security Hub pass")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
