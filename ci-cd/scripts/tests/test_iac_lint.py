"""Tests for the infrastructure code linter (standard library only; run with python3 -I)."""

from __future__ import annotations

import contextlib
import io
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import iac_lint as lint  # noqa: E402


class IacLintTest(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name)
        self.module = self.dir / "modules" / "m"
        (self.module / "tests").mkdir(parents=True)
        self.write(".terraform.lock.hcl", "")
        self.write(
            "main.tf",
            'terraform {\n  required_providers {\n    aws = {\n      source  = "hashicorp/aws"\n'
            '      version = "6.75.0"\n    }\n  }\n}\nresource "aws_vpc" "v" {}\n',
        )
        self.write("tests/m.tftest.hcl", 'mock_provider "aws" {}\n')

    def write(self, name: str, text: str) -> None:
        path = self.module / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")

    def refused(self, text: str, message: str, name: str = "bad.tf") -> None:
        self.write(name, text)
        errors = lint.lint(self.dir)
        self.assertTrue(any(message in e for e in errors), f"{text!r} not refused: {errors}")
        (self.module / name).unlink()
        self.assertEqual(lint.lint(self.dir), [])

    def accepted(self, text: str) -> None:
        self.write("good.tf", text)
        self.assertEqual(lint.lint(self.dir), [])
        (self.module / "good.tf").unlink()

    def test_the_repository_passes(self) -> None:
        self.assertEqual(lint.lint(lint.DEFAULT_DIR), [])

    def test_module_rules(self) -> None:
        self.refused('provider "aws" {}', "block in a module")
        self.refused('terraform {\n  backend "s3" {}\n}', "block in a module")
        self.refused("terraform {\n  cloud {}\n}", "block in a module")
        self.refused('provider "aws" {}', "use mock_provider", "tests/bad.tftest.hcl")

    def test_opentofu_only_features(self) -> None:
        self.refused("terraform {\n  encryption {\n  }\n}", "encryption block")
        self.refused('x = cidrcontains("a", "b")', "cidrcontains")
        self.refused("", "OpenTofu-only file", "bad.tofu")

    def test_secrets_in_state(self) -> None:
        for kind in ("aws_iam_access_key", "aws_secretsmanager_secret_version", "aws_eks_cluster_auth"):
            self.refused(f'resource "{kind}" "x" {{}}', "secret in state")
        self.refused('ephemeral "aws_kms_secrets" "x" {}', "ephemeral blocks")
        self.refused('resource "aws_db_instance" "x" { password = var.p }', "argument password")
        self.refused("  master_password = var.p", "argument master_password")
        self.accepted("x = { manage_master_user_password = true }")

    def test_literals(self) -> None:
        account = "1234" * 3
        self.refused(f'x = "{account}"', "literal account id")
        self.refused(f'x = "arn:aws:iam::{account}:root"', "literal account id")
        self.refused(f'x = "{account}"', "literal account id", "tests/bad.tftest.hcl")
        synthetic = "7" * 12
        self.refused(f'x = "{synthetic}"', "literal account id")
        self.write("tests/good.tftest.hcl", f'mock_provider "aws" {{}}\nx = "{synthetic}"\n')
        self.assertEqual(lint.lint(self.dir), [])
        self.refused('x = "eu-central-1"', "literal region")
        self.refused('x = "com.amazonaws.us-east-1.s3"', "literal region")

    def test_inline_policies(self) -> None:
        self.refused('data "aws_iam_policy_document" "x" {}', "inline policy")
        self.refused("p = jsonencode({ Statement = [] })", "inline policy")
        self.refused('p = "{\\"Statement\\": []}"', "inline policy")
        self.refused('p = <<EOT\n{"Statement": []}\nEOT', "inline policy")

    def test_versions_and_files(self) -> None:
        head = 'terraform { required_providers { aws = { source = "hashicorp/aws"'
        self.refused(head + ', version = "~> 6.0" } } }', "not pinned exactly")
        self.refused(head + " } } }", "not pinned exactly")
        self.refused("{}", "variable", "real.auto.tfvars")
        self.refused("{}", "state", "terraform.tfstate.backup")
        self.refused("{}", "JSON", "main.tf.json")
        self.refused("x", "unexpected file", "run.sh")

    def test_code_that_runs_or_is_downloaded(self) -> None:
        self.refused('resource "aws_vpc" "x" {\n  provisioner "local-exec" {}\n}', "provisioner block")
        self.refused('resource "aws_vpc" "x" { provisioner "local-exec" {} }', "provisioner block")
        self.refused('data "external" "x" {}', "not an AWS type")
        self.refused('resource "random_password" "x" {}', "not an AWS type")
        for source in ("git::https://example.test/m", "terraform-aws-modules/vpc/aws", "../../../../x"):
            self.refused(f'module "x" {{ source = "{source}" }}', "literal path inside")
        self.accepted('module "x" { source = "../m" }')
        self.refused('variables {}\nrun "x" {}', "would use the real provider", "tests/bad.tftest.hcl")

    def test_network_paths_must_be_listed(self) -> None:
        for kind in ("aws_route", "aws_nat_gateway", "aws_vpc_security_group_egress_rule", "aws_eip",
                     "aws_route53_resolver_firewall_rule", "aws_route53_resolver_endpoint", "aws_vpc_dhcp_options",
                     "aws_route53_zone", "aws_networkmanager_vpc_attachment", "aws_ec2_client_vpn_endpoint",
                     "aws_db_instance", "aws_db_proxy", "aws_rds_cluster"):  # fmt: skip
            self.refused(f'resource "{kind}" "x" {{}}', "GUARDED does not list")

    def test_a_closed_module_takes_listed_resources_only(self) -> None:
        file = self.dir / "modules" / "parser" / "x.tf"

        def found(text: str) -> list[str]:
            return [message for _, message in lint.check_text(text, file, self.dir / "modules")]

        self.assertEqual(found('resource "aws_ecs_task_definition" "this" {}'), [])
        for text in (
            'resource "aws_ecs_task_definition" "second" {}',
            'resource "aws_iam_role_policy_attachment" "x" {}',
            'resource "aws_s3_bucket" "x" {}',
            'module "x" { source = "../network" }',
        ):
            self.assertTrue(any("closed module" in m for m in found(text)), text)
        for text in (
            'data "aws_lambda_invocation" "x" {}',
            'x = var.environment == "prod" ? 1 : 2',
            "lifecycle { ignore_changes = [policy] }",
            "removed {\n  from = aws_vpc.parser\n}",
        ):
            self.assertTrue(any("closed module" in m for m in found(text)), text)

    def test_the_registry_is_a_closed_module(self) -> None:
        file = self.dir / "modules" / "registry" / "x.tf"
        for text in (
            'resource "aws_ecrpublic_repository" "x" {}',
            'resource "aws_ecr_pull_through_cache_rule" "x" {}',
            'resource "aws_ecr_replication_configuration" "second" {}',
            'resource "aws_ecr_registry_policy" "x" {}',
            'resource "aws_ecr_lifecycle_policy" "x" {}',
            "lifecycle { ignore_changes = [image_tag_mutability] }",
        ):
            found = lint.check_text(text, file, self.dir / "modules")
            self.assertTrue(any("closed module" in message for _, message in found), text)

    def test_the_archives_lock_is_written_out(self) -> None:
        for module in sorted(lint.LOCKED):
            file = self.dir / "modules" / module / "x.tf"
            for text, wrong in (
                ('mode = "COMPLIANCE"\ndays = local.retention.lock_days', None),
                ("days = each.value", None),
                ('resource "aws_s3_bucket_policy" "this" {\n  policy = local.policy\n}', None),
                ('output "rendered_policy" {\n  value = local.policy\n}', None),
                ("days = 1", "not from local.retention"),
                ('resource "aws_s3_bucket_policy" "this" {\n  policy = templatefile("a", {})\n}', "policy is not local.policy"),
                ('resource "aws_s3_bucket_policy" "this" {\n  policy = local.other\n}', "policy is not local.policy"),
                ('output "rendered_policy" {\n  value = templatefile("a", {})\n}', "value is not local.policy"),
                ('output "rendered_policy" {\n  value = local.policy_2\n}', "value is not local.policy"),
                ("mode = local.retention.mode", None),
                ("mode = var.mode", "from a variable"),
                ('prod = { mode = "COMPLIANCE", lock_days = var.days }', "from a variable"),
                ("lock_days = max(1, var.days)", "from a variable"),
                ("filter {\n  tag {\n  }\n}", "expiry by tag"),
                ("filter {\n  and {\n  }\n}", "expiry by and"),
                ('resource "aws_s3_bucket_replication_configuration" "this" {}', "closed module"),
                ('resource "aws_s3_bucket_object_lock_configuration" "this" {}', "prevent_destroy"),
            ):
                found = [message for _, message in lint.check_text(text, file, self.dir / "modules")]
                self.assertEqual(any(wrong in m for m in found) if wrong else found == [], True, (module, text, found))

    def test_a_trail_takes_no_key(self) -> None:
        trail = 'resource "aws_cloudtrail" "x" {\n  name = "a"\n  lifecycle {\n    prevent_destroy = true\n  }\n'
        self.accepted(trail + "}")
        self.refused(trail + "  kms_key_id = var.key\n}", "a trail with a KMS key")

    def test_a_registry_belongs_in_its_own_module(self) -> None:
        for kind in ("aws_ecr_replication_configuration", "aws_ecr_registry_policy", "aws_ecrpublic_repository"):
            self.refused(f'resource "{kind}" "x" {{}}', "GUARDED does not list")
            root = self.dir / "live" / "shared" / "x.tf"
            found = lint.check_text(f'resource "{kind}" "x" {{}}', root, self.dir / "modules")
            self.assertTrue(any("GUARDED does not list" in message for _, message in found))

    def test_organisation_resources_belong_in_their_own_module(self) -> None:
        for kind in ("aws_organizations_policy_attachment", "aws_organizations_account", "aws_organizations_policy"):
            text = f'resource "{kind}" "x" {{\n  lifecycle {{\n    prevent_destroy = true\n  }}\n}}'
            self.refused(text, "GUARDED does not list")
            if kind != "aws_organizations_account":
                own = self.dir / "modules" / "org-guardrails" / "x.tf"
                found = lint.check_text(f'resource "{kind}" "this" {{}}', own, self.dir / "modules")
                self.assertEqual([m for _, m in found], [f"{kind}.this needs prevent_destroy = true"])
            for path in ("live/management/x.tf", "modules/org-guardrails/x.tf"):
                found = lint.check_text(text, self.dir / path, self.dir / "modules")
                self.assertEqual(len(found), 1, (kind, path, found))

    def test_shared_modules_treat_environments_alike(self) -> None:
        for text, wrong in (
            ('tags = {\n    "psc:env"  = var.environment\n}', False),
            ('x = lookup({ prod = "MUTABLE" }, var.environment, "IMMUTABLE")', True),
            ('x = "${var.environment}-a"', True),
            ('"psc:env" = var.environment, x = 1', True),
            # A name may carry the environment, a setting may not.
            ('  name_prefix = "psc-${var.cell}-${var.environment}"', False),
            ('  name_prefix = "psc-${var.cell}-${var.environment}" == "a"', True),
            ('  multi_az = "psc-${var.cell}-${var.environment}" == "psc-cell-1-prod"', True),
        ):
            for module in (
                "data",
                "data-copy",
                "registry",
                "org-guardrails",
                "org-trail",
                "org-detection",
                "guardduty",
                "security-hub",
            ):
                file = self.dir / "modules" / module / "x.tf"
                found = [message for _, message in lint.check_text(text, file, self.dir / "modules")]
                self.assertEqual(found == ["var.environment outside the psc:env tag"], wrong, (module, text, found))

    def test_a_name_cannot_decide_a_setting(self) -> None:
        file = self.dir / "modules" / "data" / "x.tf"
        for text, wrong in (
            ('names = { for db in local.databases : db => "${local.name_prefix}-${db}" }', 0),
            ("tags = merge(local.tags, { Name = 1 })", 0),
            ('days = lookup({ "psc-cell-2-dev" = 1 }, local.name_prefix, 35)', 1),
            ('days = lookup({ dev = 1 }, local.tags["psc:env"], 35)', 1),
        ):
            self.assertEqual(len(lint.check_text(text, file, self.dir / "modules")), wrong, text)

    def test_the_security_modules_stay_protected(self) -> None:
        self.assertLessEqual({"guardduty", "org-detection", "org-guardrails", "org-trail", "security-hub"}, lint.CLOSED)
        self.assertLessEqual({"audit-batcher", "data", "data-copy", "database-setup"}, lint.CLOSED & lint.ENVIRONMENT_FREE)
        self.assertLessEqual({"aws_db_instance", "aws_db_instance_automated_backups_replication"}, lint.KEPT)
        hub = {kind for module, kind, _ in lint.GUARDED if module == "security-hub"} - {
            "aws_cloudwatch_event_rule",
            "aws_cloudwatch_event_target",
        }
        self.assertEqual(len(hub), 4)
        self.assertLessEqual(hub | {"aws_securityhub_organization_admin_account", "aws_organizations_policy"}, lint.KEPT)

    def test_what_must_not_be_destroyed(self) -> None:
        for kind in lint.KEPT:
            if lint.GUARDED_TYPES.fullmatch(kind):
                continue  # refused outside its own module anyway
            block = f'resource "{kind}" "x" {{\n  lifecycle {{\n    prevent_destroy = VALUE\n  }}\n}}'
            self.accepted(block.replace("VALUE", "true"))
            self.refused(block.replace("VALUE", "false"), "needs prevent_destroy")
            self.refused(f'resource "{kind}" "x" {{}}\nlocals {{\n  prevent_destroy = true\n}}', "needs prevent_destroy")
        file = self.dir / "modules" / "registry" / "x.tf"
        found = lint.check_text('resource "aws_ecr_repository" "this" {}', file, self.dir / "modules")
        self.assertEqual([m for _, m in found], ["aws_ecr_repository.this needs prevent_destroy = true"])
        for module, kind in (("data", "aws_db_instance"), ("data-copy", "aws_db_instance_automated_backups_replication")):
            file = self.dir / "modules" / module / "x.tf"
            found = lint.check_text(f'resource "{kind}" "this" {{}}', file, self.dir / "modules")
            self.assertEqual([m for _, m in found], [f"{kind}.this needs prevent_destroy = true"])

    def test_policies_on_a_role_itself(self) -> None:
        self.refused('resource "aws_iam_role" "x" { managed_policy_arns = var.p }', "managed_policy_arns on a role")
        self.refused('resource "aws_iam_role" "x" {\n  inline_policy {\n  }\n}', "inline_policy on a role")

    def test_inline_network_paths(self) -> None:
        group = 'resource "aws_security_group" "x" {{ {} }}'
        for text in (
            group.format("ingress { from_port = 443 }"),
            group.format('dynamic "ingress" { for_each = [1] }'),
            group.format("egress = [{ from_port = 0 }]"),
            'resource "aws_route_table" "x" {\n  route {\n  }\n}',
            'resource "aws_route_table" "x" {\n  route = var.routes\n}',
        ):
            self.refused(text, "inline")
        self.accepted(group.format("ingress = []\n  egress = [ ]"))
        self.accepted("x = { route_table_id = 1 }\ny = local.ingress")

    def test_module_sources_are_literal_and_other_sources_are_free(self) -> None:
        self.refused('module "x" { source = var.src }', "literal path inside")
        self.refused('module "x" { source = "./${var.x}" }', "literal path inside")
        self.refused('module "x" {}', "literal path inside")
        self.accepted('resource "aws_s3_object" "x" { source = "file.json" }')

    def test_secret_arguments_in_objects(self) -> None:
        self.refused('x = { "client_secret" = var.s }', "argument client_secret")
        self.refused("x = { client_secret : var.s }", "argument client_secret")
        self.accepted("x = var.client_secret == null")

    def test_mock_must_replace_the_default_provider(self) -> None:
        aliased = 'mock_provider "aws" {\n  alias = "other"\n}\n'
        self.refused(aliased, "would use the real provider", "tests/bad.tftest.hcl")

    def test_line_numbers(self) -> None:
        self.refused('x = 1\n\n\nprovider "aws" {}', "bad.tf:4: provider block")

    def test_nothing_hides_the_rest_of_a_file(self) -> None:
        rest = '\nresource "aws_iam_access_key" "x" {}\n'
        for prefix in (
            'x = "${join("/*", var.x)}"',
            'x = "${replace(var.x, "//", "/")}"',
            'x = "arn/*"',
            'x = <<EOT\n/* not a comment " \nEOT',
            "x = <<-EOT\n  # text\n  EOT",
            'x = <<END-POLICY\n/* text "\nEND-POLICY',
            'x = "a \\" /* b"',
            'x = "$${literal}/*"',
        ):
            self.refused(prefix + rest, "aws_iam_access_key puts a secret")
        self.refused('x = "${replace(var.x, "#", "")}" y = "eu-central-1"', "literal region")
        self.refused("/* never closed" + rest, "comment is not closed")
        self.refused("x = <<EOT\nnever closed" + rest, "heredoc is not closed")
        self.refused('x = "never closed' + rest, "string is not closed")

    def test_missing_lock_tests_and_symlink(self) -> None:
        (self.module / "link.tf").symlink_to(self.module / "main.tf")
        (self.module / ".terraform.lock.hcl").unlink()
        (self.module / "tests" / "m.tftest.hcl").unlink()
        errors = "\n".join(lint.lint(self.dir))
        for message in ("symlink", "no provider lock file", "no tests"):
            self.assertIn(message, errors)

    def test_comments_are_ignored_but_strings_are_not(self) -> None:
        self.write("ok.tf", '# eu-central-1\n// provider "aws" {}\n/* encryption {\n} */\nx = "a # b"\n')
        self.assertEqual(lint.lint(self.dir), [])
        self.refused('x = "# eu-central-1"', "literal region")
        self.refused('/* a */ provider "aws" {}', "block in a module")

    def test_nothing_to_check_fails(self) -> None:
        with tempfile.TemporaryDirectory() as empty, contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(lint.main(["lint", empty]), 1)


if __name__ == "__main__":
    unittest.main()
