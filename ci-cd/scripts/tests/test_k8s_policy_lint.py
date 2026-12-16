"""Self-tests for k8s_policy_lint.py: the repository manifests pass and seeded bad policies fail."""

from __future__ import annotations

import contextlib
import io
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any, Callable

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import k8s_policy_lint as lint  # noqa: E402

Docs = list[dict[str, Any]]


def policy(docs: Docs, name: str) -> dict[str, Any]:
    return next(d for d in docs if d["metadata"]["name"] == name)


def rule(docs: Docs, name: str, direction: str, index: int) -> dict[str, Any]:
    return policy(docs, name)["spec"][direction][index]


def pod(namespace: str, app: str) -> dict[str, Any]:
    return {"namespaceSelector": {"matchLabels": {lint.NS_NAME: namespace}}, "podSelector": {"matchLabels": {lint.NAME: app}}}


class K8sPolicyLintTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp())
        self.dir = self.tmp / "k8s"
        shutil.copytree(lint.DEFAULT_DIR, self.dir)

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp)

    def mutate(self, file: str, change: Callable[[Docs], None]) -> None:
        path = self.dir / file
        docs = [d for d in yaml.safe_load_all(path.read_text()) if d]
        change(docs)
        path.write_text(yaml.safe_dump_all(docs))

    def assertFlags(self, fragment: str) -> None:
        problems = lint.lint(self.dir)
        self.assertTrue(any(fragment in p for p in problems), f"expected {fragment!r} in {problems}")

    def test_repository_manifests_pass(self) -> None:
        self.assertEqual(lint.lint(lint.DEFAULT_DIR), [])

    def test_namespace_without_restricted_pod_security(self) -> None:
        self.mutate(
            "namespaces.yaml", lambda d: d[1]["metadata"]["labels"].update({"pod-security.kubernetes.io/enforce": "baseline"})
        )
        self.assertFlags("namespace psc-ai: pod-security enforce")

    def test_namespace_without_default_deny(self) -> None:
        self.mutate("network-policies/psc-collectors.yaml", lambda d: d.clear())
        self.assertFlags("namespace psc-collectors: no default-deny")

    def test_default_deny_of_ingress_only(self) -> None:
        self.mutate("network-policies/psc-ai.yaml", lambda d: policy(d, "default-deny")["spec"].update(policyTypes=["Ingress"]))
        self.assertFlags("must be a default deny of both directions")

    def test_ai_reaching_the_business_database(self) -> None:
        def change(d: Docs) -> None:
            rule(d, "ai-egress", "egress", 1)["to"] = [{"ipBlock": {"cidr": f"${{business_db_subnet_cidr_{z}}}"}} for z in "abc"]

        self.mutate("network-policies/psc-ai.yaml", change)
        self.assertFlags("unreviewed egress flow ('psc-ai/ai-orchestrator', 'business_db_subnet', 'TCP', 5432)")

    def test_ai_reaching_the_internet(self) -> None:
        def change(d: Docs) -> None:
            internet = {"ipBlock": {"cidr": "0.0.0.0/0", "except": lint.INTERNET_EXCEPT}}
            policy(d, "ai-egress")["spec"]["egress"].append({"to": [internet], "ports": [{"protocol": "TCP", "port": 443}]})

        self.mutate("network-policies/psc-ai.yaml", change)
        self.assertFlags("unreviewed egress flow ('psc-ai/ai-orchestrator', 'internet', 'TCP', 443)")

    def test_another_pod_on_the_pipeline_listener(self) -> None:
        self.mutate(
            "network-policies/psc-core.yaml",
            lambda d: rule(d, "core-ingress-pipeline", "ingress", 0)["from"].append(pod("psc-ai", "ai-orchestrator")),
        )
        self.assertFlags("unreviewed ingress flow ('psc-ai/ai-orchestrator', 'psc-core/core', 'TCP', 8082)")

    def test_missing_pipeline_flow(self) -> None:
        self.mutate("network-policies/psc-core.yaml", lambda d: rule(d, "core-ingress-pipeline", "ingress", 0)["from"].pop(1))
        self.assertFlags("missing ingress flow ('psc-evidence/dlp-stage'")

    def test_all_namespaces_selector(self) -> None:
        def change(d: Docs) -> None:
            rule(d, "core-ingress-tools", "ingress", 0)["from"] = [
                {"namespaceSelector": {}, "podSelector": {"matchLabels": {lint.NAME: "x"}}}
            ]

        self.mutate("network-policies/psc-core.yaml", change)
        self.assertFlags("namespaceSelector must match exactly one namespace")

    def test_all_pods_selector_as_peer(self) -> None:
        self.mutate(
            "network-policies/psc-core.yaml",
            lambda d: rule(d, "core-ingress-tools", "ingress", 0).update({"from": [{"podSelector": {}}]}),
        )
        self.assertFlags("podSelector must match exactly one")

    def test_rule_without_peers(self) -> None:
        self.mutate("network-policies/psc-core.yaml", lambda d: rule(d, "core-ingress-tools", "ingress", 0).pop("from"))
        self.assertFlags("a rule must have exactly 'from' and 'ports'")

    def test_rule_with_empty_peers(self) -> None:
        self.mutate("network-policies/psc-core.yaml", lambda d: rule(d, "core-ingress-tools", "ingress", 0).update({"from": []}))
        self.assertFlags("allows every peer")

    def test_rule_without_ports(self) -> None:
        self.mutate("network-policies/psc-core.yaml", lambda d: rule(d, "core-ingress-tools", "ingress", 0).update({"ports": []}))
        self.assertFlags("allows every port")

    def test_port_range(self) -> None:
        self.mutate(
            "network-policies/psc-core.yaml",
            lambda d: rule(d, "core-ingress-tools", "ingress", 0)["ports"][0].update(endPort=9000),
        )
        self.assertFlags("no endPort")

    def test_literal_cidr(self) -> None:
        self.mutate(
            "network-policies/psc-core.yaml",
            lambda d: rule(d, "core-egress", "egress", 0)["to"][0]["ipBlock"].update(cidr="10.0.0.0/8"),
        )
        self.assertFlags("is not a declared subnet group placeholder")

    def test_subnet_group_missing_a_zone(self) -> None:
        self.mutate("network-policies/psc-core.yaml", lambda d: rule(d, "core-egress", "egress", 0)["to"].pop(2))
        self.assertFlags("lists zones ['a', 'b'], not a, b and c")

    def test_one_sided_flow(self) -> None:
        self.mutate("network-policies/psc-ai.yaml", lambda d: d.remove(policy(d, "ai-ingress-core")))
        self.assertFlags("egress ('psc-core/core', 'psc-ai/ai-orchestrator', 'TCP', 8443) has no matching ingress")

    def test_policy_selecting_by_other_labels(self) -> None:
        self.mutate(
            "network-policies/psc-ai.yaml",
            lambda d: policy(d, "ai-egress")["spec"].update(podSelector={"matchLabels": {"tier": "ai"}}),
        )
        self.assertFlags("podSelector must match exactly one app.kubernetes.io/name")

    def test_policy_in_an_undeclared_namespace(self) -> None:
        self.mutate("network-policies/psc-ai.yaml", lambda d: policy(d, "ai-egress")["metadata"].update(namespace="default"))
        self.assertFlags("is not declared in namespaces.yaml")

    def test_ingress_from_the_internet(self) -> None:
        def change(d: Docs) -> None:
            rule(d, "core-ingress-alb", "ingress", 0)["from"] = [
                {"ipBlock": {"cidr": "0.0.0.0/0", "except": lint.INTERNET_EXCEPT}}
            ]

        self.mutate("network-policies/psc-core.yaml", change)
        self.assertFlags("ingress from the internet is not allowed")

    def test_repeated_policy_name(self) -> None:
        def change(d: Docs) -> None:
            narrow = {
                "apiVersion": "networking.k8s.io/v1",
                "kind": "NetworkPolicy",
                "metadata": {"name": "default-deny", "namespace": "psc-core"},
            }
            narrow["spec"] = {"podSelector": {"matchLabels": {lint.NAME: "core"}}, "policyTypes": ["Ingress"], "ingress": []}
            d.append(narrow)

        self.mutate("network-policies/psc-core.yaml", change)
        self.assertFlags("policy name repeated in psc-core")

    def test_namespace_wide_policy_with_another_name(self) -> None:
        self.mutate("network-policies/psc-ai.yaml", lambda d: policy(d, "default-deny")["metadata"].update(name="deny-all"))
        self.assertFlags("only the policy named default-deny may select every pod")

    def test_unchecked_file_types_and_folders(self) -> None:
        (self.dir / "network-policies" / "extra.yml").write_text("kind: NetworkPolicy\n")
        (self.dir / "network-policies" / "nested").mkdir()
        (self.dir / "network-policies" / "nested" / "x.yaml").write_text("kind: NetworkPolicy\n")
        (self.dir / "deployment.yaml").write_text("kind: Deployment\n")
        problems = lint.lint(self.dir)
        for name in ("network-policies/extra.yml", "network-policies/nested/x.yaml", "deployment.yaml"):
            self.assertTrue(any(p.startswith(name + ":") for p in problems), (name, problems))

    def test_duplicate_yaml_key(self) -> None:
        path = self.dir / "network-policies" / "psc-ai.yaml"
        path.write_text(path.read_text().replace("  name: ai-egress\n", "  name: ai-egress\n  name: other\n", 1))
        self.assertFlags("duplicate key 'name'")

    def test_yaml_anchor_and_merge_key(self) -> None:
        path = self.dir / "network-policies" / "psc-collectors.yaml"
        path.write_text(path.read_text() + "---\nbase: &b {kind: NetworkPolicy}\nother:\n  <<: *b\n")
        self.assertFlags("YAML anchors are not allowed")

    def test_malformed_document(self) -> None:
        path = self.dir / "network-policies" / "psc-collectors.yaml"
        path.write_text(path.read_text() + "---\n- just a list\n")
        self.assertFlags("every document must be a mapping with metadata.name")

    def test_boolean_port(self) -> None:
        self.mutate(
            "network-policies/psc-core.yaml", lambda d: rule(d, "core-ingress-tools", "ingress", 0)["ports"][0].update(port=True)
        )
        self.assertFlags("must be a plain decimal number")

    def test_named_port(self) -> None:
        self.mutate(
            "network-policies/psc-core.yaml",
            lambda d: rule(d, "core-ingress-tools", "ingress", 0)["ports"][0].update(port="https"),
        )
        self.assertFlags("must be a plain decimal number")

    def test_omitted_protocol(self) -> None:
        self.mutate(
            "network-policies/psc-core.yaml", lambda d: rule(d, "core-ingress-tools", "ingress", 0)["ports"][0].pop("protocol")
        )
        self.assertFlags("must have exactly protocol and port")

    def test_match_expressions_selector(self) -> None:
        def change(d: Docs) -> None:
            policy(d, "ai-egress")["spec"]["podSelector"] = {"matchExpressions": [{"key": lint.NAME, "operator": "Exists"}]}

        self.mutate("network-policies/psc-ai.yaml", change)
        self.assertFlags("podSelector must match exactly one app.kubernetes.io/name")

    def test_pod_identity_for_an_unreviewed_workload(self) -> None:
        def change(d: Docs) -> None:
            pi = {"to": [{"ipBlock": {"cidr": lint.POD_IDENTITY_CIDR}}], "ports": [{"protocol": "TCP", "port": 80}]}
            policy(d, "core-migrate-egress")["spec"]["egress"].append(pi)

        self.mutate("network-policies/psc-core.yaml", change)
        self.assertFlags("unreviewed egress flow ('psc-core/core-migrate', 'pod-identity-agent', 'TCP', 80)")

    def test_internet_except_without_private_ranges(self) -> None:
        def change(d: Docs) -> None:
            rule(d, "core-egress", "egress", 3)["to"][0]["ipBlock"]["except"] = ["${vpc_cidr}", "169.254.169.254/32"]

        self.mutate("network-policies/psc-core.yaml", change)
        self.assertFlags("internet egress must except exactly")

    def test_merge_key_without_anchor(self) -> None:
        path = self.dir / "network-policies" / "psc-collectors.yaml"
        path.write_text(path.read_text() + "---\nother: {<<: {kind: NetworkPolicy}}\n")
        self.assertFlags("merge keys are not allowed")

    def test_octal_port(self) -> None:
        path = self.dir / "network-policies" / "psc-core.yaml"
        path.write_text(path.read_text().replace("port: 8083}", "port: 017623}", 1))
        self.assertFlags("must be a plain decimal number")

    def test_symlink(self) -> None:
        (self.dir / "network-policies" / "linked").symlink_to(self.tmp)
        self.assertFlags("network-policies/linked: symlinks are not allowed")

    def test_namespace_declared_twice(self) -> None:
        self.mutate("namespaces.yaml", lambda d: d.append(d[0]))
        self.assertFlags("namespace psc-core: declared twice")

    def test_pinned_pod_security_version(self) -> None:
        self.mutate(
            "namespaces.yaml",
            lambda d: d[0]["metadata"]["labels"].update({"pod-security.kubernetes.io/enforce-version": "v1.20"}),
        )
        self.assertFlags("Pod Security version labels")

    def test_cli_exit_codes(self) -> None:
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(lint.main(["lint", str(self.dir)]), 0)
            self.mutate("network-policies/psc-collectors.yaml", lambda d: d.clear())
            self.assertEqual(lint.main(["lint", str(self.dir)]), 1)


if __name__ == "__main__":
    unittest.main()
