#!/usr/bin/env python3
"""Kubernetes network policy linter (increment 1.7 L2, ADR-0021 §2-3, rev 2 and 3).

Reads infrastructure/k8s (namespaces.yaml and network-policies/*.yaml), works out every flow the
NetworkPolicies allow, and compares it with the reviewed flow table below. Any flow that is not in
the table, or a table flow that is missing, fails. It also fails on:

- a namespace without Pod Security Admission "restricted" (enforce, audit, warn) or without a
  default-deny policy for both directions;
- a rule that allows every peer or every port (missing or empty from/to/ports, endPort,
  namespaceSelector {} or podSelector {} as a peer), or a selector other than one exact name;
- an ipBlock that is not a declared subnet group with all three zones, the Pod Identity agent, or
  internet egress (0.0.0.0/0 minus every private, shared and link-local range);
- a pod-to-pod flow allowed on one side only (egress without the matching ingress, or the reverse);
- a repeated (namespace, name) pair (a later document replaces an earlier one when applied), a
  namespace-wide policy not named default-deny, or another policy using that name;
- any file under the directory other than namespaces.yaml, README.md and network-policies/*.yaml
  (a recursive apply would apply it unchecked);
- duplicate YAML keys, anchors, aliases, merge keys, port numbers not written as plain decimals,
  or symlinks (parsers and appliers disagree on them);
- a repeated namespace, a namespace labels value that is not a mapping, or a pinned Pod Security
  version label (none is reviewed yet).

The flow table is in this file on purpose: adding a flow means changing reviewed code.
It does not validate against the Kubernetes OpenAPI schema (kubeconform is not approved yet) or
prove enforcement in a cluster (the reachability gate needs the dev cell).
Usage: k8s_policy_lint.py [k8s-dir]   (default: infrastructure/k8s). Needs PyYAML.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path
from typing import Any

import yaml

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_DIR = ROOT / "infrastructure" / "k8s"

NAME = "app.kubernetes.io/name"
NS_NAME = "kubernetes.io/metadata.name"
DNS = "kube-system/kube-dns"
INTERNET = "internet"
# Internet egress excludes every private, shared and link-local range (other VPCs, peered and
# on-premises networks, custom-networking pod ranges, instance metadata).
INTERNET_EXCEPT = ["10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10", "169.254.0.0/16"]
POD_IDENTITY = "pod-identity-agent"
POD_IDENTITY_CIDR = "169.254.170.23/32"
DEFAULT_DENY = "default-deny"
SUBNET_GROUPS = {"alb_subnet", "business_db_subnet", "checkpoint_db_subnet", "endpoint_subnet"}
PLAIN_PORT = re.compile(r"[1-9][0-9]{0,4}")
ZONED = re.compile(r"^\$\{([a-z_]+)_cidr_([abc])\}$")
PSA = ("enforce", "audit", "warn")

Flow = tuple[str, str, str, int]


def _dns(src: str) -> set[Flow]:
    return {(src, DNS, "UDP", 53), (src, DNS, "TCP", 53)}


CORE, AI = "psc-core/core", "psc-ai/ai-orchestrator"
SCANNER, DLP, CLAMD = "psc-evidence/scanner", "psc-evidence/dlp-stage", "psc-evidence/clamd"
LAUNCHER = "psc-evidence/parser-launcher"
MIGRATE, BATCHER, SETUP = "psc-core/core-migrate", "psc-core/audit-batcher", "psc-core/database-setup"

# Reviewed flow table (source, destination, protocol, port).
EXPECTED_INGRESS: set[Flow] = {
    ("alb_subnet", CORE, "TCP", 8080),
    ("alb_subnet", CORE, "TCP", 8081),
    (SCANNER, CORE, "TCP", 8082),
    (DLP, CORE, "TCP", 8082),
    (LAUNCHER, CORE, "TCP", 8082),
    (AI, CORE, "TCP", 8083),
    (CORE, AI, "TCP", 8443),
    (SCANNER, CLAMD, "TCP", 3310),
}
EXPECTED_EGRESS: set[Flow] = {
    (CORE, "business_db_subnet", "TCP", 5432),
    (CORE, AI, "TCP", 8443),
    (CORE, "endpoint_subnet", "TCP", 443),
    (CORE, INTERNET, "TCP", 443),
    (MIGRATE, "business_db_subnet", "TCP", 5432),
    (BATCHER, "business_db_subnet", "TCP", 5432),
    (AI, CORE, "TCP", 8083),
    (AI, "checkpoint_db_subnet", "TCP", 5432),
    (AI, "endpoint_subnet", "TCP", 443),
    (SCANNER, CLAMD, "TCP", 3310),
    (SCANNER, CORE, "TCP", 8082),
    (SCANNER, "endpoint_subnet", "TCP", 443),
    (LAUNCHER, CORE, "TCP", 8082),
    (LAUNCHER, "endpoint_subnet", "TCP", 443),
    (DLP, CORE, "TCP", 8082),
    (DLP, "endpoint_subnet", "TCP", 443),
    (CORE, POD_IDENTITY, "TCP", 80),
    (AI, POD_IDENTITY, "TCP", 80),
    (SCANNER, POD_IDENTITY, "TCP", 80),
    (LAUNCHER, POD_IDENTITY, "TCP", 80),
    (DLP, POD_IDENTITY, "TCP", 80),
    (BATCHER, POD_IDENTITY, "TCP", 80),
    (SETUP, "business_db_subnet", "TCP", 5432),
    (SETUP, "endpoint_subnet", "TCP", 443),
    (SETUP, POD_IDENTITY, "TCP", 80),
} | set().union(*(_dns(p) for p in (CORE, MIGRATE, BATCHER, SETUP, AI, SCANNER, LAUNCHER, DLP)))


def one_label(selector: Any, key: str) -> str | None:
    if not isinstance(selector, dict) or set(selector) != {"matchLabels"}:
        return None
    labels = selector["matchLabels"]
    if not isinstance(labels, dict) or set(labels) != {key} or not isinstance(labels[key], str):
        return None
    return str(labels[key])


def peers(rule: dict[str, Any], field: str, namespace: str, where: str, errors: list[str]) -> list[str]:
    result: list[str] = []
    entries = rule.get(field)
    if not isinstance(entries, list) or not entries:
        errors.append(f"{where}: a rule without '{field}' allows every peer")
        return result
    zones: dict[str, set[str]] = {}
    for peer in entries:
        if not isinstance(peer, dict):
            errors.append(f"{where}: peer {peer!r} is not a mapping")
            continue
        if "ipBlock" in peer:
            block = peer["ipBlock"]
            if set(peer) != {"ipBlock"} or not isinstance(block, dict):
                errors.append(f"{where}: ipBlock peers cannot be combined with selectors")
                continue
            cidr = block.get("cidr")
            if cidr == POD_IDENTITY_CIDR and "except" not in block:
                result.append(POD_IDENTITY)
                continue
            if cidr == "0.0.0.0/0":
                if block.get("except") != INTERNET_EXCEPT:
                    errors.append(f"{where}: internet egress must except exactly {INTERNET_EXCEPT}")
                result.append(INTERNET)
                continue
            match = ZONED.fullmatch(str(cidr))
            if not match or match.group(1) not in SUBNET_GROUPS or "except" in block:
                errors.append(f"{where}: ipBlock {cidr!r} is not a declared subnet group placeholder")
                continue
            zones.setdefault(match.group(1), set()).add(match.group(2))
            if match.group(1) not in result:
                result.append(match.group(1))
            continue
        if set(peer) - {"namespaceSelector", "podSelector"} or "podSelector" not in peer:
            errors.append(f"{where}: peer must name one pod (podSelector, optionally namespaceSelector)")
            continue
        ns = namespace
        if "namespaceSelector" in peer:
            ns = one_label(peer["namespaceSelector"], NS_NAME) or ""
            if not ns:
                errors.append(f"{where}: namespaceSelector must match exactly one namespace by name")
                continue
        key = "k8s-app" if ns == "kube-system" else NAME
        app = one_label(peer["podSelector"], key)
        if not app:
            errors.append(f"{where}: podSelector must match exactly one {key}")
            continue
        result.append(f"{ns}/{app}")
    for group, seen in zones.items():
        if seen != {"a", "b", "c"}:
            errors.append(f"{where}: subnet group {group} lists zones {sorted(seen)}, not a, b and c")
    return result


def ports(rule: dict[str, Any], where: str, errors: list[str]) -> list[tuple[str, int]]:
    result = []
    entries = rule.get("ports")
    if not isinstance(entries, list) or not entries:
        errors.append(f"{where}: a rule without ports allows every port")
        return result
    for entry in entries:
        if not isinstance(entry, dict) or set(entry) != {"protocol", "port"}:
            errors.append(f"{where}: port entry {entry!r} must have exactly protocol and port (no endPort)")
            continue
        port = entry["port"]
        if (
            entry["protocol"] not in {"TCP", "UDP"}
            or isinstance(port, bool)
            or not isinstance(port, int)
            or not 1 <= port <= 65535
        ):
            errors.append(f"{where}: port entry {entry!r} must be TCP/UDP with a numeric port 1-65535")
            continue
        result.append((entry["protocol"], port))
    return result


class StrictLoader(yaml.SafeLoader):
    """Safe loader that refuses duplicate keys, anchors, aliases and merge keys."""

    def compose_node(self, parent: Any, index: Any) -> Any:
        if self.check_event(yaml.AliasEvent):
            raise yaml.YAMLError("YAML aliases are not allowed")
        event = self.peek_event()
        if getattr(event, "anchor", None):
            raise yaml.YAMLError("YAML anchors are not allowed")
        return super().compose_node(parent, index)

    def construct_mapping(self, node: Any, deep: bool = False) -> Any:
        keys = []
        for key_node, value_node in node.value:
            if key_node.tag == "tag:yaml.org,2002:merge":
                raise yaml.YAMLError("YAML merge keys are not allowed")
            key = self.construct_object(key_node, deep=deep)
            if key == "port" and not (isinstance(value_node, yaml.ScalarNode) and PLAIN_PORT.fullmatch(value_node.value)):
                raise yaml.YAMLError(f"port {getattr(value_node, 'value', '?')!r} must be a plain decimal number")
            if key in keys:
                raise yaml.YAMLError(f"duplicate key {key!r}")
            keys.append(key)
        return super().construct_mapping(node, deep=deep)


def load_all(path: Path, errors: list[str]) -> list[dict[str, Any]]:
    try:
        docs = list(yaml.load_all(path.read_text(), Loader=StrictLoader))  # noqa: S506 - StrictLoader is a SafeLoader
    except yaml.YAMLError as e:
        errors.append(f"{path.name}: {e}")
        return []
    result = []
    for doc in docs:
        if doc is None:
            continue
        if (
            not isinstance(doc, dict)
            or not isinstance(doc.get("metadata"), dict)
            or not isinstance(doc["metadata"].get("name"), str)
        ):
            errors.append(f"{path.name}: every document must be a mapping with metadata.name")
            continue
        result.append(doc)
    return result


ALLOWED_FILES = {"namespaces.yaml", "README.md"}


def check_files(k8s_dir: Path) -> list[str]:
    errors = []
    for path in sorted(k8s_dir.rglob("*")):
        relative = path.relative_to(k8s_dir)
        if path.is_symlink():
            errors.append(f"{relative}: symlinks are not allowed")
            continue
        if not path.is_file():
            continue
        parts = relative.parts
        if str(relative) in ALLOWED_FILES or (len(parts) == 2 and parts[0] == "network-policies" and path.suffix == ".yaml"):
            continue
        errors.append(f"{relative}: not a file this linter checks; a recursive apply would apply it unchecked")
    return errors


def check_namespaces(docs: list[dict[str, Any]]) -> tuple[set[str], list[str]]:
    names: set[str] = set()
    errors: list[str] = []
    for doc in docs:
        if doc.get("kind") != "Namespace" or doc.get("apiVersion") != "v1":
            errors.append(f"namespaces.yaml: unexpected kind {doc.get('kind')!r}")
            continue
        name = doc["metadata"]["name"]
        if name in names:
            errors.append(f"namespace {name}: declared twice")
        names.add(name)
        labels = doc["metadata"].get("labels", {})
        if not isinstance(labels, dict):
            errors.append(f"namespace {name}: labels must be a mapping")
            continue
        pinned = sorted(k for k in labels if k.startswith("pod-security.kubernetes.io/") and k.endswith("-version"))
        if pinned:
            errors.append(f"namespace {name}: Pod Security version labels {pinned} are not reviewed yet")
        for mode in PSA:
            if labels.get(f"pod-security.kubernetes.io/{mode}") != "restricted":
                errors.append(f"namespace {name}: pod-security {mode} is not 'restricted'")
    return names, errors


def lint(k8s_dir: Path) -> list[str]:
    errors = check_files(k8s_dir)
    namespace_docs = load_all(k8s_dir / "namespaces.yaml", errors)
    namespaces, namespace_errors = check_namespaces(namespace_docs)
    errors += namespace_errors
    seen: set[tuple[str, str]] = set()
    ingress: set[Flow] = set()
    egress: set[Flow] = set()
    denied: set[str] = set()
    for path in sorted((k8s_dir / "network-policies").glob("*.yaml")):
        for doc in load_all(path, errors):
            meta = doc["metadata"]
            where = f"{path.name}:{meta.get('name')}"
            if doc.get("kind") != "NetworkPolicy" or doc.get("apiVersion") != "networking.k8s.io/v1":
                errors.append(f"{where}: only networking.k8s.io/v1 NetworkPolicy belongs here")
                continue
            namespace = meta.get("namespace")
            if namespace not in namespaces:
                errors.append(f"{where}: namespace {namespace!r} is not declared in namespaces.yaml")
                continue
            if (namespace, meta["name"]) in seen:
                errors.append(f"{where}: policy name repeated in {namespace}; the later one would replace the earlier")
                continue
            seen.add((namespace, meta["name"]))
            spec = doc.get("spec")
            if not isinstance(spec, dict):
                errors.append(f"{where}: spec must be a mapping")
                continue
            types = spec.get("policyTypes")
            if (spec.get("podSelector") == {}) != (meta["name"] == DEFAULT_DENY):
                errors.append(f"{where}: only the policy named {DEFAULT_DENY} may select every pod, and it must")
                continue
            if spec.get("podSelector") == {}:
                if set(spec) != {"podSelector", "policyTypes"} or sorted(types or []) != ["Egress", "Ingress"]:
                    errors.append(f"{where}: a policy for every pod must be a default deny of both directions")
                else:
                    denied.add(namespace)
                continue
            app = one_label(spec.get("podSelector"), NAME)
            if not app:
                errors.append(f"{where}: podSelector must match exactly one {NAME}")
                continue
            target = f"{namespace}/{app}"
            if not isinstance(types, list) or not types or set(types) - {"Ingress", "Egress"}:
                errors.append(f"{where}: policyTypes must be Ingress and/or Egress")
                continue
            if set(spec) - {"podSelector", "policyTypes", "ingress", "egress"}:
                errors.append(
                    f"{where}: unexpected spec fields {sorted(set(spec) - {'podSelector', 'policyTypes', 'ingress', 'egress'})}"
                )
            for direction, field, flows in (("Ingress", "from", ingress), ("Egress", "to", egress)):
                rules = spec.get(direction.lower())
                if (direction in types) != (rules is not None):
                    errors.append(f"{where}: policyTypes and {direction.lower()} rules disagree")
                for i, rule in enumerate(rules or []):
                    rule_where = f"{where} {direction.lower()}[{i}]"
                    if not isinstance(rule, dict) or set(rule) != {field, "ports"}:
                        errors.append(f"{rule_where}: a rule must have exactly '{field}' and 'ports'")
                        continue
                    for peer in peers(rule, field, namespace, rule_where, errors):
                        if peer == INTERNET and direction == "Ingress":
                            errors.append(f"{rule_where}: ingress from the internet is not allowed")
                        for protocol, port in ports(rule, rule_where, errors):
                            flows.add(
                                (peer, target, protocol, port) if direction == "Ingress" else (target, peer, protocol, port)
                            )
    for ns in sorted(namespaces - denied):
        errors.append(f"namespace {ns}: no default-deny NetworkPolicy")
    for name, actual, expected in (("ingress", ingress, EXPECTED_INGRESS), ("egress", egress, EXPECTED_EGRESS)):
        errors += [f"unreviewed {name} flow {f}" for f in sorted(actual - expected)]
        errors += [f"missing {name} flow {f}" for f in sorted(expected - actual)]

    def pod(name: str) -> bool:
        return "/" in name and name != DNS

    errors += [f"egress {f} has no matching ingress" for f in sorted(egress) if pod(f[0]) and pod(f[1]) and f not in ingress]
    errors += [f"ingress {f} has no matching egress" for f in sorted(ingress) if pod(f[0]) and pod(f[1]) and f not in egress]
    return errors


def main(argv: list[str]) -> int:
    k8s_dir = Path(argv[1]) if len(argv) > 1 else DEFAULT_DIR
    problems = lint(k8s_dir)
    for p in problems:
        print(f"k8s-policy: {p}", file=sys.stderr)
    if problems:
        return 1
    print(f"k8s-policy: {len(EXPECTED_INGRESS)} ingress and {len(EXPECTED_EGRESS)} egress flows match the reviewed table")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
