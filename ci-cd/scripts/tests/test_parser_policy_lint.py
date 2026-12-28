"""Tests for the parser policy linter and its render check (standard library only; run with python3 -I)."""

from __future__ import annotations

import json
import shutil
import sys
import tempfile
import unittest
from collections.abc import Callable
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import audit_batcher_render_check as batcher  # noqa: E402
import database_setup_render_check as setup  # noqa: E402
import kms_policy_lint as kms  # noqa: E402
import parser_policy_lint as parser  # noqa: E402
import parser_render_check as render  # noqa: E402

FILLED = render.values("dev", "eu-central-1")


def reviewed(name: str) -> list[dict[str, Any]]:
    statements: list[dict[str, Any]] = json.loads((parser.DEFAULT_DIR / name).read_text())["Statement"]
    return statements


class ParserPolicyLintTest(unittest.TestCase):
    def setUp(self) -> None:
        self.dir = Path(self.enterContext(tempfile.TemporaryDirectory()))
        for kind in parser.POLICIES:
            shutil.copytree(parser.DEFAULT_DIR / kind, self.dir / kind)

    def refused(self, name: str, change: Callable[[Any], None], message: str) -> None:
        path = self.dir / name
        original = path.read_text()
        document = json.loads(original)
        change(document)
        path.write_text(json.dumps(document))
        errors = parser.lint(self.dir)
        self.assertTrue(any(message in e for e in errors), errors)
        path.write_text(original)
        self.assertEqual(parser.lint(self.dir), [])

    def test_reviewed_policies_pass(self) -> None:
        self.assertEqual(parser.lint(parser.DEFAULT_DIR), [])

    def test_what_the_policies_allow(self) -> None:
        """Written out from the files, so that a change of the linter's own table fails here."""
        cluster = "arn:aws:ecs:${region}:${core_account_id}:cluster/${name}"
        tasks = "arn:aws:ecs:${region}:${core_account_id}:task/${name}/*"
        granted = {
            action: (s["Resource"], s.get("Condition"))
            for s in reviewed("iam/parser-launcher.json")
            for action in kms.as_list(s["Action"])
        }
        self.assertEqual(
            granted,
            {
                "ecs:RunTask": (
                    "arn:aws:ecs:${region}:${core_account_id}:task-definition/${name}:*",
                    {"ArnEquals": {"ecs:cluster": cluster}, "StringNotEqualsIgnoreCase": {"ecs:enable-execute-command": "true"}},
                ),
                "ecs:DescribeTasks": (tasks, None),
                "ecs:StopTask": (tasks, None),
                "ecs:ListTasks": ("*", {"ArnEquals": {"ecs:cluster": cluster}}),
                "ecs:TagResource": (tasks, {"StringEquals": {"ecs:CreateAction": "RunTask"}}),
                "iam:PassRole": (
                    "arn:aws:iam::${core_account_id}:role/psc-parser-execution",
                    {"StringEquals": {"iam:PassedToService": "ecs-tasks.amazonaws.com"}},
                ),
            },
        )
        image = "arn:aws:ecr:${region}:${registry_account_id}:repository/psc-parser"
        for name in ("iam/parser-execution.json", "endpoints/parser-ecr.json"):
            by_resource = {s["Resource"]: set(kms.as_list(s["Action"])) for s in reviewed(name)}
            self.assertEqual(by_resource["*"], {"ecr:GetAuthorizationToken"})
            pull = {"ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"}
            self.assertEqual(by_resource, {"*": {"ecr:GetAuthorizationToken"}, image: pull})
        self.assertEqual(
            reviewed("iam/parser-execution.json")[1]["Condition"], {"StringEquals": {"aws:SourceVpc": "${parser_vpc_id}"}}
        )
        links = {"ArnEquals": {"aws:PrincipalArn": "arn:aws:iam::${core_account_id}:role/psc-parser-launcher"}}
        self.assertEqual(
            {s["Resource"]: (s["Action"], s.get("Condition")) for s in reviewed("endpoints/parser-s3.json")},
            {
                "arn:aws:s3:::${quarantine_bucket}/*": ("s3:GetObject", links),
                "arn:aws:s3:::${intermediate_bucket}/*": ("s3:PutObject", links),
                "arn:aws:s3:::prod-${region}-starport-layer-bucket/*": ("s3:GetObject", None),
            },
        )

    def test_who_may_take_the_roles(self) -> None:
        [launcher], [execution] = (reviewed(f"iam/parser-{n}-trust.json") for n in ("launcher", "execution"))
        self.assertEqual(launcher["Principal"], {"Service": "pods.eks.amazonaws.com"})
        self.assertEqual(
            launcher["Condition"]["StringEquals"],
            {
                "aws:RequestTag/eks-cluster-arn": "${eks_cluster_arn}",
                "aws:RequestTag/kubernetes-namespace": "psc-evidence",
                "aws:RequestTag/kubernetes-service-account": "parser-launcher",
            },
        )
        self.assertEqual(execution["Principal"], {"Service": "ecs-tasks.amazonaws.com"})

    def test_the_audit_batcher(self) -> None:
        self.assertEqual(
            {s["Action"]: (s["Resource"], s.get("Condition")) for s in reviewed("iam/audit-batcher.json")},
            {
                "rds-db:connect": (
                    "arn:aws:rds-db:${region}:${core_account_id}:dbuser:${database_resource_id}/psc_audit",
                    None,
                ),
                "s3:PutObject": ("arn:aws:s3:::${anchor_bucket}/chains/*", None),
                "s3:GetObject": ("arn:aws:s3:::${anchor_bucket}/*", None),
                "s3:ListBucket": ("arn:aws:s3:::${anchor_bucket}", None),
            },
        )
        [trust] = reviewed("iam/audit-batcher-trust.json")
        self.assertEqual(trust["Principal"], {"Service": "pods.eks.amazonaws.com"})
        self.assertEqual(
            trust["Condition"]["StringEquals"],
            {
                "aws:RequestTag/eks-cluster-arn": "${eks_cluster_arn}",
                "aws:RequestTag/kubernetes-namespace": "psc-core",
                "aws:RequestTag/kubernetes-service-account": "audit-batcher",
            },
        )
        for resource in ("*", "arn:aws:rds-db:${region}:${core_account_id}:dbuser:*/psc_audit"):
            self.refused(
                "iam/audit-batcher.json",
                lambda p, r=resource: p["Statement"][0].update(Resource=r),
                "LogInToTheBusinessDatabase: not one",
            )

    def test_the_audit_batchers_rendering(self) -> None:
        filled = batcher.values("dev", "eu-central-1", "db-ABCDEFGHIJKL01234")
        good = {k: kms.fill((parser.DEFAULT_DIR / "iam" / n).read_text(), filled) for k, n in batcher.FILES.items()}
        self.assertEqual(batcher.problems(good, filled), [])
        wider = good | {"permissions": good["permissions"].replace("db-ABCDEFGHIJKL01234", "*")}
        self.assertEqual(batcher.problems(wider, filled), ["permissions: differs from the reviewed template"])
        self.assertEqual(len(batcher.problems({"trust": good["trust"]}, filled)), 1)

    def test_the_database_setup(self) -> None:
        [only] = reviewed("iam/database-setup.json")
        self.assertEqual((only["Action"], only["Resource"]), ("secretsmanager:GetSecretValue", "${master_secret_arn}"))
        [trust] = reviewed("iam/database-setup-trust.json")
        self.assertEqual(trust["Condition"]["StringEquals"]["aws:RequestTag/kubernetes-service-account"], "database-setup")
        self.refused(
            "iam/database-setup.json", lambda p: p["Statement"][0].update(Resource="*"), "ReadTheEmergencyPassword: not one"
        )
        filled = setup.variables("dev", "eu-central-1")
        good = {k: kms.fill((parser.DEFAULT_DIR / "iam" / n).read_text(), filled) for k, n in setup.FILES.items()}
        self.assertEqual(batcher.problems(good, filled, setup.FILES), [])
        wider = good | {"permissions": good["permissions"].replace(setup.SECRET, "*")}
        self.assertEqual(batcher.problems(wider, filled, setup.FILES), ["permissions: differs from the reviewed template"])

    def test_every_statement_is_required_and_exact(self) -> None:
        for kind, files in parser.POLICIES.items():
            for name in files:
                for i, statement in enumerate(reviewed(f"{kind}/{name}")):
                    with self.subTest(policy=name, sid=statement["Sid"]):
                        exact = f"{kind}/{name}: {statement['Sid']}: not one of the exact"
                        file = f"{kind}/{name}"
                        self.refused(file, lambda p, i=i: p["Statement"].pop(i), "missing statement")
                        for key in statement:
                            if key != "Sid":
                                self.refused(file, lambda p, i=i, k=key: p["Statement"][i].pop(k), exact)

    def test_wider_rights(self) -> None:
        def update(i: int, **change: Any) -> Callable[[Any], None]:
            return lambda p: p["Statement"][i].update(change)

        launcher, s3 = "iam/parser-launcher.json", "endpoints/parser-s3.json"
        self.refused(launcher, update(0, Action="ecs:*"), "StartParserTasks: not one")
        self.refused(launcher, update(0, Action=["ecs:RunTask", "ecs:RegisterTaskDefinition"]), "StartParserTasks: not one")
        self.refused(launcher, update(0, Resource="*"), "StartParserTasks: not one")
        self.refused(launcher, update(4, Resource="*"), "PassTheExecutionRole: not one")
        both = [parser.EXECUTION, parser.ROLE + "psc-core"]
        self.refused(launcher, update(4, Resource=both), "PassTheExecutionRole: not one")
        self.refused(s3, update(0, Resource="arn:aws:s3:::*"), "ReadUploadsWithTheLaunchersLinks: not one")
        self.refused(s3, update(1, Action=["s3:PutObject", "s3:GetObject"]), "WriteOutputWithTheLaunchersLinks: not one")
        self.refused(s3, update(2, Resource="arn:aws:s3:::*"), "ReadImageLayers: not one")
        self.refused("endpoints/parser-ecr.json", update(1, Principal="*"), "PullTheParserImage: not one")
        self.refused("iam/parser-execution-trust.json", update(0, Principal={"AWS": "*"}), "EcsTasks: not one")
        extra = {"Sid": "Extra", "Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}
        self.refused("iam/parser-execution.json", lambda p: p["Statement"].append(extra), "Extra: not one")
        self.refused(launcher, lambda p: p["Statement"].append(p["Statement"][0]), "without a unique Sid")
        self.refused(launcher, lambda p: p.update(Id="x"), "must have exactly")

    def test_manifests_and_files(self) -> None:
        self.refused("iam/manifest.json", lambda m: m["roles"].pop(), "iam: the manifest differs")
        self.refused("endpoints/manifest.json", lambda m: m["endpoints"][0].update(file="x"), "endpoints: the manifest differs")
        (self.dir / "iam" / "other.json").write_text("{}")
        self.assertEqual(parser.lint(self.dir), ["iam: files not listed ['other.json']"])
        (self.dir / "iam" / "other.json").unlink()
        path = self.dir / "iam" / "parser-launcher.json"
        path.write_text(path.read_text().replace('"Version"', '"Version": "2012-10-17", "Version"', 1))
        self.assertTrue(any("duplicate JSON keys" in e for e in parser.lint(self.dir)))
        path.unlink()
        self.assertEqual(len(parser.lint(self.dir)), 1)


class ParserRenderCheckTest(unittest.TestCase):
    def setUp(self) -> None:
        self.rendered: dict[str, Any] = {
            kind: {name: kms.fill(path.read_text(), FILLED) for name, path in files.items()}
            for kind, files in render.templates().items()
        }
        self.rendered["container"] = render.container(FILLED)

    def test_correct_rendering_passes(self) -> None:
        self.assertEqual(render.problems(self.rendered, FILLED), [])

    def test_a_weaker_container_is_found(self) -> None:
        good = self.rendered["container"]
        for change in (
            {"logConfiguration": {"logDriver": "awslogs"}},
            {"user": "root"},
            {"readonlyRootFilesystem": False},
            {"entryPoint": ["sh", "-c", "python"]},
            {"linuxParameters": {"capabilities": {"drop": ["ALL"]}, "initProcessEnabled": True}},
            {"linuxParameters": {"capabilities": {"add": ["SYS_PTRACE"], "drop": []}, "initProcessEnabled": False}},
            {"image": "psc-parser:latest"},
            {"environment": [*good["environment"], {"name": "SSL_CERT_FILE", "value": "/work/ca"}]},
        ):
            with self.subTest(change=change):
                self.rendered["container"] = good | change
                self.assertEqual(render.problems(self.rendered, FILLED), ["the container differs from the reviewed one"])

    def test_wrong_policies_are_found(self) -> None:
        endpoints = self.rendered["endpoints"]
        endpoints["s3"] = endpoints["s3"].replace(FILLED["intermediate_bucket"], FILLED["quarantine_bucket"])
        self.assertEqual(render.problems(self.rendered, FILLED), ["endpoints s3: differs from the reviewed template"])
        endpoints["s3"] = endpoints["s3"].replace("1" * 12, "${core_account_id}")
        self.assertIn("endpoints s3: placeholder left in the policy", render.problems(self.rendered, FILLED))
        del endpoints["s3"]
        self.assertEqual(len(render.problems(self.rendered, FILLED)), 1)
        trust = self.rendered["trust"]
        trust["psc-parser-launcher"], trust["psc-parser-execution"] = trust.values()
        swapped = {n: trust[m] for n, m in zip(trust, reversed(trust), strict=True)}
        self.rendered["trust"] = swapped
        self.assertEqual(len([p for p in render.problems(self.rendered, FILLED) if p.startswith("trust")]), 2)


if __name__ == "__main__":
    unittest.main()
