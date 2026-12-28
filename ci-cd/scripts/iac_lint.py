#!/usr/bin/env python3
"""Rules for the infrastructure code that `tofu validate` cannot check (infrastructure/README.md §4).

Reads every file under infrastructure/modules and infrastructure/live and fails on:

- known OpenTofu-only features, so a return to Terraform stays possible (ADR-0014, D-22): .tofu
  files, encryption blocks and some functions. The list is not complete;
- code that runs or is downloaded: provisioners, connection blocks, any provider or resource type
  other than hashicorp/aws, module sources outside infrastructure/modules;
- a provider configuration, state backend or cloud block in a module (only live/ roots have them),
  and a test file without a mocked AWS provider (it would use the real one);
- resource types and arguments that put a secret in state, and all ephemeral blocks (policy);
- literal account ids (tests may use twelve equal digits), and regions outside tests;
- policy text written inline: policies come from infrastructure/policies, where they are linted;
- a provider version that is missing or not pinned exactly, or a module without lock file or tests;
- a route, gateway, endpoint, peering, resolver or security group rule, container registry or organisation resource that
  GUARDED does not list, or a rule or route written inside a security group or route table;
- a database, bucket, key, queue, user pool, image repository or organisation rule without prevent_destroy;
- an environment that changes more than a tag in a module that serves all environments;
- state, plan and variable files, symlinks, and files of an unexpected type.

It reads text, not the parsed language, so it supports review and does not replace it: names built
at run time, for example, are not seen. Standard library only.
Usage: iac_lint.py [infrastructure-dir]
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_DIR = ROOT / "infrastructure"

ALLOWED_NAMES = {".terraform.lock.hcl", "README.md"}
ALLOWED_SUFFIXES = (".tf", ".tftest.hcl")
FORBIDDEN_FILES = re.compile(r"(\.tfstate|\.tfplan|\.tfvars|\.tfvars\.json|\.tf\.json|\.tofu|\.tofutest\.hcl)(\.|$)")
SECRET_TYPES = (
    "aws_cognito_user_pool_client",
    "aws_ecr_authorization_token",
    "aws_eks_cluster_auth",
    "aws_iam_access_key",
    "aws_iam_service_specific_credential",
    "aws_iam_user_login_profile",
    "aws_key_pair",
    "aws_kms_secrets",
    "aws_secretsmanager_random_password",
    "aws_secretsmanager_secret_version",
    "aws_ssm_parameter",
    "aws_vpn_connection",
)
SECRET_ARGUMENT = re.compile(
    r"\b(password|master_password|client_secret|secret_string|secret_binary|private_key|auth_token|"
    r"tunnel[12]_preshared_key)\"?\s*(?:=(?!=)|:)"
)
TOFU_ONLY = ("cidrcontains", "base64gunzip", "urldecode")
REGION = re.compile(
    r"\b(?:af|ap|ca|cn|eu|il|me|mx|sa|us)(?:-gov|-iso[a-z]?)?-"
    r"(?:central|north|south|east|west|northeast|northwest|southeast|southwest)-[1-9]\b"
)
ACCOUNT = re.compile(r"(?<![0-9A-Za-z.])[0-9]{12}(?![0-9A-Za-z.])")
ACCOUNT_IN_TEST = re.compile(r"(?<![0-9A-Za-z.])(?!([0-9])\1{11})[0-9]{12}(?![0-9A-Za-z.])")
HEREDOC = re.compile(r"<<-?\s*([A-Za-z_][\w-]*)[ \t]*\n")

# Types that open a network path, the resolver's among them: DNS carries data too. A module may contain only
# the ones listed for it here, so adding a path means changing reviewed code. The tests of a module cannot
# show that something is absent.
GUARDED_TYPES = re.compile(
    r"aws_(default_)?(route|nat_gateway|internet_gateway(_attachment)?|egress_only_internet_gateway|"
    r"vpc_security_group_(ingress|egress)_rule|security_group_rule|vpc_security_group_rules_exclusive|"
    r"vpc_peering_connection\w*|vpc_ipv[46]_cidr_block_association|vpn_\w+|customer_gateway|dx_\w+|"
    r"ec2_transit_gateway\w*|vpclattice_\w+|network_interface_sg_attachment|eip|eip_association|"
    r"vpc_endpoint|route_table_association|vpc_endpoint_route_table_association|"
    r"vpc_endpoint_service|vpc_endpoint_security_group_association|vpc_endpoint_policy|main_route_table_association|"
    r"route53_resolver_\w+|route53_zone(_association)?|route53profiles_\w+|vpc_dhcp_options(_association)?|"
    r"networkmanager_\w+|ec2_client_vpn_\w+|vpc_security_group_vpc_association|vpc_endpoint_subnet_association|"
    r"network_interface(_attachment)?|ec2_instance_connect_endpoint|"
    # Not a network path, but the way by which code gets in (ADR-0015 amendment 3).
    r"ecr_\w+|ecrpublic_\w+|"
    # Databases hold every customer's records, so only the reviewed modules make one (ADR-0024 rev 5).
    r"db_\w+|rds_\w+|"
    # The organisation and its rules, which limit every account (ADR-0014 amendment 1).
    r"organizations_\w+)"
)
GUARDED = {
    ("audit-anchors", "aws_s3_bucket", "this"),
    ("audit-anchors", "aws_s3_bucket_public_access_block", "this"),
    ("audit-anchors", "aws_s3_bucket_ownership_controls", "this"),
    ("audit-anchors", "aws_s3_bucket_versioning", "this"),
    ("audit-anchors", "aws_s3_bucket_object_lock_configuration", "this"),
    ("audit-anchors", "aws_s3_bucket_server_side_encryption_configuration", "this"),
    ("audit-anchors", "aws_s3_bucket_policy", "this"),
    ("audit-anchors", "aws_s3_bucket_lifecycle_configuration", "this"),
    ("audit-batcher", "aws_eks_pod_identity_association", "this"),
    ("audit-batcher", "aws_iam_role", "this"),
    ("audit-batcher", "aws_iam_role_policies_exclusive", "this"),
    ("audit-batcher", "aws_iam_role_policy", "this"),
    ("audit-batcher", "aws_iam_role_policy_attachments_exclusive", "this"),
    ("database-setup", "aws_eks_pod_identity_association", "this"),
    ("database-setup", "aws_iam_role", "this"),
    ("database-setup", "aws_iam_role_policies_exclusive", "this"),
    ("database-setup", "aws_iam_role_policy", "this"),
    ("database-setup", "aws_iam_role_policy_attachments_exclusive", "this"),
    ("data", "aws_cloudwatch_log_group", "this"),
    ("data", "aws_db_instance", "this"),
    ("data", "aws_db_parameter_group", "this"),
    ("data", "aws_db_subnet_group", "this"),
    ("data", "aws_security_group", "client"),
    ("data", "aws_security_group", "database"),
    ("data", "aws_vpc_security_group_egress_rule", "client_to_database"),
    ("data", "aws_vpc_security_group_ingress_rule", "database_from_client"),
    ("data", "aws_vpc_security_group_rules_exclusive", "database"),
    ("data-copy", "aws_db_instance_automated_backups_replication", "this"),
    ("network", "aws_route", "alb_internet"),
    ("network", "aws_internet_gateway", "core"),
    ("network", "aws_route_table_association", "this"),
    ("network", "aws_vpc_endpoint", "interface"),
    ("network", "aws_vpc_security_group_ingress_rule", "endpoint_from_app"),
    ("guardduty", "aws_cloudwatch_event_rule", "alarm"),
    ("guardduty", "aws_cloudwatch_event_rule", "forward"),
    ("guardduty", "aws_cloudwatch_event_target", "alarm"),
    ("guardduty", "aws_cloudwatch_event_target", "forward"),
    ("guardduty", "aws_guardduty_detector", "this"),
    ("guardduty", "aws_guardduty_detector_feature", "this"),
    ("guardduty", "aws_guardduty_organization_configuration", "this"),
    ("guardduty", "aws_guardduty_organization_configuration_feature", "this"),
    ("guardduty", "aws_iam_role", "forwarder"),
    ("guardduty", "aws_iam_role_policies_exclusive", "forwarder"),
    ("guardduty", "aws_iam_role_policy", "forwarder"),
    ("guardduty", "aws_iam_role_policy_attachments_exclusive", "forwarder"),
    ("guardduty", "aws_sns_topic", "this"),
    ("guardduty", "aws_sns_topic_policy", "this"),
    ("org-detection", "aws_guardduty_organization_admin_account", "this"),
    ("org-detection", "aws_organizations_policy", "ai_opt_out"),
    ("org-detection", "aws_organizations_policy", "security_hub"),
    ("org-detection", "aws_organizations_policy_attachment", "ai_opt_out"),
    ("org-detection", "aws_organizations_policy_attachment", "security_hub"),
    ("org-detection", "aws_securityhub_organization_admin_account", "this"),
    ("security-hub", "aws_cloudwatch_event_rule", "alarm"),
    ("security-hub", "aws_cloudwatch_event_target", "alarm"),
    ("security-hub", "aws_securityhub_configuration_policy", "this"),
    ("security-hub", "aws_securityhub_configuration_policy_association", "this"),
    ("security-hub", "aws_securityhub_finding_aggregator", "this"),
    ("security-hub", "aws_securityhub_organization_configuration", "this"),
    ("org-guardrails", "aws_organizations_policy", "this"),
    ("org-guardrails", "aws_organizations_policy_attachment", "this"),
    ("org-trail", "aws_cloudtrail", "this"),
    ("org-trail", "aws_cloudwatch_log_group", "this"),
    ("org-trail", "aws_cloudwatch_log_metric_filter", "this"),
    ("org-trail", "aws_cloudwatch_metric_alarm", "event"),
    ("org-trail", "aws_cloudwatch_metric_alarm", "heartbeat"),
    ("org-trail", "aws_iam_role", "this"),
    ("org-trail", "aws_iam_role_policies_exclusive", "this"),
    ("org-trail", "aws_iam_role_policy", "this"),
    ("org-trail", "aws_iam_role_policy_attachments_exclusive", "this"),
    ("org-trail", "aws_sns_topic", "this"),
    ("org-trail", "aws_sns_topic_policy", "this"),
    ("parser", "aws_route_table_association", "this"),
    ("parser", "aws_vpc_endpoint", "s3"),
    ("parser", "aws_vpc_endpoint", "registry"),
    ("parser", "aws_vpc_security_group_egress_rule", "task_to_s3"),
    ("parser", "aws_vpc_security_group_egress_rule", "task_to_registry"),
    ("parser", "aws_vpc_security_group_ingress_rule", "registry_from_task"),
    ("parser", "aws_route53_resolver_firewall_config", "this"),
    ("parser", "aws_route53_resolver_firewall_domain_list", "allowed"),
    ("parser", "aws_route53_resolver_firewall_domain_list", "everything"),
    ("parser", "aws_route53_resolver_firewall_rule_group", "this"),
    ("parser", "aws_route53_resolver_firewall_rule", "allow"),
    ("parser", "aws_route53_resolver_firewall_rule", "block"),
    ("parser", "aws_route53_resolver_firewall_rule_group_association", "this"),
    ("parser", "aws_default_route_table", "locked"),
    ("parser", "aws_default_security_group", "locked"),
    ("parser", "aws_ecs_cluster", "this"),
    ("parser", "aws_ecs_task_definition", "this"),
    ("parser", "aws_iam_role", "this"),
    ("parser", "aws_iam_role_policies_exclusive", "this"),
    ("parser", "aws_iam_role_policy", "this"),
    ("parser", "aws_iam_role_policy_attachments_exclusive", "this"),
    ("parser", "aws_route_table", "this"),
    ("parser", "aws_security_group", "registry"),
    ("parser", "aws_security_group", "task"),
    ("parser", "aws_subnet", "this"),
    ("parser", "aws_vpc", "parser"),
    ("registry", "aws_ecr_repository", "this"),
    ("registry", "aws_ecr_repository_policy", "this"),
    ("registry", "aws_ecr_registry_scanning_configuration", "this"),
    ("registry", "aws_ecr_replication_configuration", "this"),
    ("trail-archive", "aws_s3_bucket", "this"),
    ("trail-archive", "aws_s3_bucket_public_access_block", "this"),
    ("trail-archive", "aws_s3_bucket_ownership_controls", "this"),
    ("trail-archive", "aws_s3_bucket_versioning", "this"),
    ("trail-archive", "aws_s3_bucket_object_lock_configuration", "this"),
    ("trail-archive", "aws_s3_bucket_server_side_encryption_configuration", "this"),
    ("trail-archive", "aws_s3_bucket_policy", "this"),
    ("trail-archive", "aws_s3_bucket_lifecycle_configuration", "this"),
}
# In these modules every resource must be listed in GUARDED, whatever its type, and none may come from
# another module. parser isolates hostile files, where a second task definition or role would matter as well;
# registry decides what runs, where a public repository or a pull-through cache would be a way in;
# org-detection, org-guardrails and org-trail act in the management account; guardduty and security-hub watch every account;
# audit-anchors and trail-archive hold what must never change; data and data-copy hold every customer's records;
# audit-batcher writes what must never change; database-setup reads the password to all of them.
CLOSED = {
    *(
        "audit-anchors",
        "audit-batcher",
        "data",
        "data-copy",
        "database-setup",
        "guardduty",
        "org-detection",
        "org-guardrails",
        "org-trail",
        "parser",
        "registry",
        "security-hub",
        "trail-archive",
    )
}
# Locked for good: the lock is written out in main.tf, and objects expire by age only.
LOCKED = {"audit-anchors", "trail-archive"}
# Serves every environment alike, so none may get settings of its own.
ENVIRONMENT_FREE = {
    *(
        "audit-batcher",
        "data",
        "data-copy",
        "database-setup",
        "guardduty",
        "org-detection",
        "org-guardrails",
        "org-trail",
        "registry",
        "security-hub",
    ),
}
# What cannot be brought back once it is gone (infrastructure/README.md §4.7).
# A module with another such type, for example a file system, must extend this.
KEPT = {
    "aws_cloudtrail",
    "aws_cloudwatch_log_group",
    "aws_cognito_user_pool",
    "aws_db_instance",
    "aws_db_instance_automated_backups_replication",
    "aws_ecr_repository",
    "aws_guardduty_detector",
    "aws_guardduty_organization_admin_account",
    "aws_kms_key",
    "aws_organizations_policy",
    "aws_organizations_policy_attachment",
    "aws_securityhub_configuration_policy",
    "aws_securityhub_configuration_policy_association",
    "aws_securityhub_finding_aggregator",
    "aws_securityhub_organization_admin_account",
    "aws_securityhub_organization_configuration",
    "aws_rds_cluster",
    "aws_s3_bucket",
    "aws_s3_bucket_object_lock_configuration",
    "aws_sqs_queue",
}
CLOSED_DATA = {
    ("aws_caller_identity", "current"),
    ("aws_organizations_organization", "current"),
    ("aws_organizations_organizational_unit_descendant_accounts", "platform"),
    ("aws_region", "current"),
    ("aws_sns_topic", "findings"),
}


class Unreadable(ValueError):
    """The text ends inside a comment, string or heredoc, so nothing after it could be checked."""


def strip_comments(text: str) -> str:
    """Removes #, // and /* */ comments from code; keeps strings, heredocs and line numbers.

    Follows nested ${ } and %{ } inside strings, where quotes start new strings.
    """
    out: list[str] = []
    # Each entry is "string", or the number of open braces of an interpolation.
    stack: list[str | int] = []
    i = 0
    while i < len(text):
        c, pair = text[i], text[i : i + 2]
        if stack and stack[-1] == "string":
            if c == "\\" or text.startswith(("$${", "%%{"), i):
                step = 2 if c == "\\" else 3
                out.append(text[i : i + step])
                i += step
            elif pair in ("${", "%{"):
                stack.append(1)
                out.append(pair)
                i += 2
            else:
                if c == '"':
                    stack.pop()
                elif c == "\n":
                    raise Unreadable("a string is not closed")
                out.append(c)
                i += 1
            continue
        heredoc = HEREDOC.match(text, i) if pair == "<<" else None
        if heredoc:
            end = re.compile(rf"^[ \t]*{heredoc.group(1)}[ \t]*$", re.M).search(text, heredoc.end())
            if not end:
                raise Unreadable("a heredoc is not closed")
            out.append(text[i : end.end()])
            i = end.end()
        elif c == "#" or pair == "//":
            while i < len(text) and text[i] != "\n":
                i += 1
        elif pair == "/*":
            close = text.find("*/", i + 2)
            if close < 0:
                raise Unreadable("a comment is not closed")
            out.append(" " + "\n" * text.count("\n", i, close))
            i = close + 2
        else:
            if c == '"':
                stack.append("string")
            elif stack and isinstance(stack[-1], int):
                stack[-1] += (c == "{") - (c == "}")
                if stack[-1] == 0:
                    stack.pop()
            out.append(c)
            i += 1
    if stack:
        raise Unreadable("a string is not closed")
    return "".join(out)


def _block(code: str, start: int) -> str:
    """The text of a block whose opening brace ends at start. Braces in strings count, and balance."""
    depth, i = 1, start
    while i < len(code) and depth:
        depth += (code[i] == "{") - (code[i] == "}")
        i += 1
    return code[start : i - 1]


def _source_ok(source: str, file: Path, modules: Path) -> bool:
    if not source.startswith(("./", "../")):
        return False
    return (file.parent / source).resolve().is_relative_to(modules.resolve())


def check_text(text: str, file: Path, modules: Path) -> list[tuple[int, str]]:
    """Findings (line, message) of one .tf or .tftest.hcl file."""
    is_test = file.name.endswith(".tftest.hcl")
    in_module = file.is_relative_to(modules)
    module = file.relative_to(modules).parts[0] if in_module else ""
    try:
        code = strip_comments(text)
    except Unreadable as problem:
        return [(1, f"cannot be read: {problem}")]
    found: list[tuple[int, str]] = []

    def scan(pattern: str, message: str) -> None:
        for match in re.finditer(pattern, code, re.M):
            text_start = match.start() + len(match.group(0)) - len(match.group(0).lstrip("{}; \t\n"))
            found.append((code.count("\n", 0, text_start) + 1, message.format(*match.groups())))

    start = r"(?:^|[{};])\s*"
    scan(start + r'encryption\s*(?:\{|")', "OpenTofu-only encryption block")
    for name in TOFU_ONLY:
        scan(rf"\b{name}\s*\(", f"OpenTofu-only function {name}")
    scan(start + r'(provisioner|connection)\s*(?:"[^"]*"\s*)?\{', "{0} block runs code outside OpenTofu")
    scan(start + r'ephemeral\s+"', "ephemeral blocks are not used (secrets stay in AWS)")
    if in_module and not is_test:
        scan(start + r'(provider|backend)\s+"', "{0} block in a module")
        scan(start + r"cloud\s*\{", "cloud block in a module")
        # Rules and routes written inside a security group or route table would not show as a resource.
        scan(start + r"(ingress|egress|route)\s*\{", "inline {0} block; use a resource that GUARDED lists")
        scan(start + r'dynamic\s+"(ingress|egress|route)"', "inline {0} block; use a resource that GUARDED lists")
        scan(r"\b(managed_policy_arns|inline_policy)\b", "{0} on a role; use aws_iam_role_policy")
        if module in CLOSED:
            # The tests see few environments, and never what drift is ignored.
            scan(r"\s\?\s", "conditional in a closed module")
            scan(r"\b(ignore_changes)\b", "{0} in a closed module")
            scan(start + r"(removed|import|moved)\s*\{", "{0} block in a closed module")
        if module in LOCKED:
            scan(r"\b(mode|days|years|lock_days|expiry_days)\s*=[^\n]*\bvar\.", "{0} of a lock or expiry from a variable")
            scan(start + r"(tag|and)\s*\{", "expiry by {0}")
            # The render check reads local.policy, so nothing else may reach the bucket or the output.
            for name, block in (
                ("policy", r'resource\s+"aws_s3_bucket_policy"\s+"[^"]*"'),
                ("value", r'output\s+"rendered_policy"'),
            ):
                for match in re.finditer(start + block + r"\s*\{", code, re.M):
                    body = _block(code, match.end())
                    if not re.search(rf"^\s*{name}\s*=\s*local\.policy\s*$", body, re.M):
                        found.append((code.count("\n", 0, match.end()) + 1, f"{name} is not local.policy"))
            scan(r"^\s*(days)\s*=(?!\s*(?:each\.value|local\.retention\.lock_days)\s*$)", "{0} is not from local.retention")
        if module in ENVIRONMENT_FREE and file.name != "variables.tf":
            # A name may carry the environment, on a line of its own that is written exactly so.
            name = r'name_prefix\s*=\s*"psc-\$\{var\.cell\}-\$\{var\.environment\}"'
            tag = r'"psc:env"\s*=\s*var\.environment'
            scan(rf"^(?!\s*(?:{tag}|{name})\s*$).*\b(var\.environment)\b", "{0} outside the psc:env tag")
            # Otherwise a setting could look the environment up through them.
            scan(r"^(?!\s*names\s*=).*\b(local\.name_prefix)\b", "{0} outside local.names")
            scan(r"(local\.tags\s*[\[.])", "a value read from local.tags")
        scan(start + r"(ingress|egress|route)\s*=(?!\s*\[\s*\])", "inline {0}; only an empty list is allowed")
    if is_test:
        scan(start + r'provider\s+"', "real provider in a test; use mock_provider")
        mocks = re.findall(r'^\s*mock_provider\s+"aws"\s*\{([^{}]*)', code, re.M)
        if not any("alias" not in body for body in mocks):
            found.append((1, 'test without a default mock_provider "aws" would use the real provider'))
    for match in re.finditer(start + r'(resource|data)\s+"([^"]*)"\s+"([^"]*)"', code, re.M):
        line = code.count("\n", 0, match.start(1)) + 1
        kind, name, label = match.groups()
        if not name.startswith("aws_"):
            found.append((line, f"{name} is not an AWS type; other providers are not approved"))
        if name in SECRET_TYPES:
            found.append((line, f"{name} puts a secret in state"))
        if name == "aws_iam_policy_document":
            found.append((line, "inline policy; use infrastructure/policies"))
        listed = (module, name, label) in GUARDED
        if kind == "resource" and module in CLOSED and not is_test and not listed:
            found.append((line, f"{name}.{label} is not listed in GUARDED, and {module} is a closed module"))
        elif kind == "data" and module in CLOSED and (name, label) not in CLOSED_DATA:
            found.append((line, f"data source {name}.{label} is not listed for the closed module {module}"))
        elif kind == "resource" and GUARDED_TYPES.fullmatch(name) and not listed:
            found.append(
                (line, f"{name}.{label} is a network path, registry or organisation resource that GUARDED does not list")
            )
        if kind == "resource" and name in KEPT and not is_test:
            if not re.search(r"\bprevent_destroy\s*=\s*true\b", _block(code, code.index("{", match.end()) + 1)):
                found.append((line, f"{name}.{label} needs prevent_destroy = true"))
    if not is_test:
        scan(SECRET_ARGUMENT.pattern, "argument {0} would put a secret in state")
        for match in re.finditer(start + r'resource\s+"aws_cloudtrail"\s+"[^"]*"\s*\{', code, re.M):
            if re.search(r"\bkms_key_id\b", _block(code, match.end())):
                line = code.count("\n", 0, match.end()) + 1
                found.append((line, "a trail with a KMS key could make its archive unreadable (ADR-0017 amendment 4)"))
        scan(REGION.pattern, "literal region")
        scan(r'(?:^|[{,\s"\\])Statement\\?"?\s*[=:]', "inline policy; use infrastructure/policies")
    # Tests may use the usual synthetic ids: one digit, twelve times.
    scan(ACCOUNT_IN_TEST.pattern if is_test else ACCOUNT.pattern, "literal account id")
    for match in re.finditer(start + r'module\s+"[^"]*"\s*\{', code, re.M):
        body = _block(code, match.end())
        line = code.count("\n", 0, match.end()) + 1
        if module in CLOSED:
            found.append((line, f"module block in {module}, which is a closed module"))
        source = re.search(r'(?:^|[{;\n])\s*source\s*=\s*"([^"$%]*)"\s*(?:$|[;}\n])', body)
        if not source or not _source_ok(source.group(1), file, modules):
            found.append((line, "module source must be a literal path inside infrastructure/modules"))
    for match in re.finditer(r"\brequired_providers\s*\{", code):
        body = _block(code, match.end())
        line = code.count("\n", 0, match.end()) + 1
        sources = re.findall(r'\bsource\s*=\s*"([^"]*)"', body)
        if sources != ["hashicorp/aws"]:
            found.append((line, "only the hashicorp/aws provider is approved"))
        if len(re.findall(r'\bversion\s*=\s*"[0-9]+\.[0-9]+\.[0-9]+"', body)) != 1:
            found.append((line, "provider version is missing or not pinned exactly"))
    return sorted(set(found))


def lint(directory: Path) -> list[str]:
    errors: list[str] = []
    modules = directory / "modules"
    files = 0
    for base in (modules, directory / "live"):
        for path in sorted(base.rglob("*")) if base.is_dir() else []:
            name = str(path.relative_to(directory))
            if ".terraform" in path.relative_to(base).parts:
                continue
            if path.is_symlink():
                errors.append(f"{name}: symlink")
            elif path.is_dir():
                continue
            elif FORBIDDEN_FILES.search(path.name):
                errors.append(f"{name}: state, plan, variable, JSON or OpenTofu-only file")
            elif path.name.endswith(ALLOWED_SUFFIXES):
                files += 1
                text = path.read_text(encoding="utf-8")
                errors += [f"{name}:{line}: {message}" for line, message in check_text(text, path, modules)]
            elif path.name not in ALLOWED_NAMES:
                errors.append(f"{name}: unexpected file")
    for module in sorted(p for p in modules.iterdir() if p.is_dir()) if modules.is_dir() else []:
        rel = module.relative_to(directory)
        if not (module / ".terraform.lock.hcl").is_file():
            errors.append(f"{rel}: no provider lock file")
        if not list((module / "tests").glob("*.tftest.hcl")):
            errors.append(f"{rel}: no tests")
        if not any("required_providers" in f.read_text(encoding="utf-8") for f in module.glob("*.tf")):
            errors.append(f"{rel}: no required_providers block")
    if not files:
        errors.append("no infrastructure code found")
    return errors


def main(argv: list[str]) -> int:
    errors = lint(Path(argv[1]) if len(argv) > 1 else DEFAULT_DIR)
    for error in errors:
        print(f"iac lint: {error}")
    if errors:
        return 1
    print("iac lint: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
