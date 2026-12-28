# Core cluster namespaces and network policies (increment 1.7 L2)

Plain Kubernetes YAML for the core cluster's unit namespaces and their NetworkPolicies
(ADR-0021 §2-3, rev 2 and 3). They do not depend on the IaC tool and create nothing:
`${...}` placeholders (subnet CIDRs per zone) are filled when the cell exists (B-03, ADR-0014,
AWS account). `make infra-check` runs `ci-cd/scripts/k8s_policy_lint.py` and its self-tests.

## Namespaces

`psc-core`, `psc-ai`, `psc-evidence`, `psc-testing-control` and `psc-collectors`. Each enforces,
audits and warns on Pod Security Admission `restricted`, and has a default deny for ingress and
egress. Workloads are selected by `app.kubernetes.io/name`.

## Allowed flows (everything else is denied)

| From | To | Port | Why |
|---|---|---|---|
| ALB subnets | core | 8080, 8081 | Public API and admin listener (ADR-0011, ADR-0034) |
| scanner, parser-launcher, dlp-stage (psc-evidence) | core | 8082 | Pipeline listener, mTLS (1.5c). Parser tasks never reach Core (ADR-0010 amendment 12) |
| ai-orchestrator | core | 8083 | Tool listener, mTLS (1.6a) |
| core | ai-orchestrator | 8443 | Agent runtime, mTLS (1.6b) |
| scanner | clamd | 3310 | Malware scan (ADR-0010) |
| core, core-migrate, audit-batcher, database-setup | business database subnets | 5432 | Only Core holds business database credentials (ADR-0021 §1) |
| ai-orchestrator | checkpoint database subnets | 5432 | Its own checkpoint database (ADR-0021 rev 2) |
| core, ai-orchestrator, scanner, parser-launcher, dlp-stage, database-setup | VPC endpoint subnets | 443 | AWS APIs through interface endpoints (Bedrock, S3, SQS, KMS, Secrets Manager; ECS for the launcher) |
| core | internet except 10/8, 172.16/12, 192.168/16, 100.64/10, 169.254/16 | 443 | Identity provider metadata and keys; Network Firewall enforces the domain allowlist (ADR-0021 §3) |
| core, ai-orchestrator, scanner, parser-launcher, dlp-stage, audit-batcher, database-setup | EKS Pod Identity agent 169.254.170.23 | 80 | AWS credentials (SECURITY_ARCHITECTURE §2) |
| every workload above except clamd | kube-dns | 53 UDP/TCP | Name resolution |

The flow table lives in `k8s_policy_lint.py`, so adding a flow means changing reviewed code. The
linter also refuses all-peer or all-port rules, `namespaceSelector: {}`, label selectors other
than one exact name, literal CIDRs, subnet groups missing a zone, ingress from the internet, and
pod-to-pod flows allowed on one side only, repeated policy names (a later document replaces an
earlier one), any namespace-wide policy other than `default-deny`, any file outside
`namespaces.yaml` and `network-policies/*.yaml`, and duplicate YAML keys, anchors and merge keys.

## Assumptions and limits

- **Applied file set.** "Everything else is denied" holds for pods in the `psc-*` namespaces and
  only if the deploy step applies exactly the linted files. Do not use a kustomize `namespace:`
  transformer: same-namespace peers would follow it.
- **Rendered CIDRs are partly checked.** `modules/network` refuses overlapping groups, including the
  node/pod subnets (with VPC CNI an ipBlock also matches pod IPs), and outputs a value for exactly the
  CIDR placeholders used here (`make iac-check`). A check on the exact rendered manifests still
  belongs in the deploy pipeline. The internet exception assumes the VPC uses RFC 1918 or 100.64/10 space.
- **DNS is an exfiltration path.** Every workload resolves names through CoreDNS and the VPC
  resolver, which answers for public domains. So "no internet" means no direct connections, not
  no data path. A Route 53 Resolver DNS Firewall allowlist for the core VPC needs an ADR-0021
  amendment (open; THREAT_MODEL TM-60).
- **Labels are identity.** Anyone who can create a pod in a `psc-*` namespace with a reviewed
  `app.kubernetes.io/name` inherits its flows. An admission policy binding each name to its
  service account and signed image, and pod create/exec limited to the deploy identity, are
  open (the mTLS listeners still check certificates).
- **Endpoints are not told apart.** NetworkPolicy limits workloads to "some VPC endpoint on
  443". Which endpoint each pod may use (for example AI to Bedrock only) comes from endpoint
  security groups, endpoint policies and IAM, and needs reachability-gate tests.
- **Flows not designed yet.** OpenTelemetry export (ADR-0013: collector placement open), metrics
  scraping, a separate ALB health-check port, the audit batcher's Object Lock path, and how
  `core-migrate` gets its login token (its AWS role, ADR-0021 rev 4; that adds the Pod Identity agent).
  Each needs a reviewed table entry.
- **Network Firewall and SNI.** Domain rules match the TLS SNI, which is not tied to the
  destination IP: a compromised Core could reach any public IP on 443 with an allowed SNI, and
  reach public AWS endpoints past the VPC endpoint policies. IP-pinned rules or a fixed metadata
  host for the identity provider would narrow this (open; THREAT_MODEL TM-61).
- **Pod Identity enforcement.** The reachability gate must confirm that the VPC CNI agent filters
  pod traffic to 169.254.170.23; if it does not, this rule documents intent only.
- **ALB target type `ip`.** The ALB rule assumes it; instance targets would arrive from node
  IPs. 8080 and 8081 share the ALB subnets, so admin separation rests on ALB listener rules and
  WAF (TM-26), not on NetworkPolicy.
- **Other namespaces.** kube-system add-ons, cert-manager, the ADOT collector and the load
  balancer controller are outside this set and are limited only by security groups.
- **Pod Security version.** Not pinned (`enforce-version`), because the EKS version is not fixed
  yet. Pin it to the cluster minor version when it is.
- **IPv4 only.** A dual-stack cluster would deny IPv6, including Pod Identity over IPv6.
- **Enforcement is not proven here.** NetworkPolicy is enforced by the VPC CNI network policy agent with
  `POD_SECURITY_GROUP_ENFORCING_MODE=standard` (ADR-0021 rev 3). The reachability gate in the dev
  cell must show it for pods that use security groups for pods.
- **Database separation.** The business and checkpoint databases are told apart by subnet. If
  they share subnets, only their security groups keep the AI service off the business database
  (ADR-0021 rev 2). The IaC must give them distinct subnets, or rely on security groups alone and say so.
- **S3 through an interface endpoint.** NetworkPolicy cannot express the S3 gateway endpoint's
  prefix list, so S3 must be reached through an interface endpoint in the endpoint subnets.
- **Kubelet probes.** Health probes come from the node. Whether the VPC CNI agent allows them
  without an explicit rule must be checked in the cell. No probe rule is added here.
- **Namespace label.** `kubernetes.io/metadata.name` is set by the API server, so namespaces are
  matched by their real names.
- **Not designed yet.** The testing control plane (ADR-0012) and collectors (ADR-0023) have
  default deny only, because their flows are not designed yet.
- **ClamAV signatures differ from ADR-0010.** ADR-0010 stage 2 wants signatures from an internal
  mirror refreshed by a separate job. Here clamd has no egress at all, so signatures are only as
  fresh as the pinned image until the mirror job and its flow exist.
- **The audit batcher** is a program of its own since ADR-0017 amendment 5 (`AuditBatchMain`), but has no manifest: its image and way to the third region are open. Its role is in `modules/audit-batcher`; the login token is made in the pod and needs only the Pod Identity agent (amendment 6).
- **The setup job of the database** reaches the endpoint subnets for Secrets Manager. It has no manifest yet.
- **Not added yet.** Pack operator, audit verifier and other jobs get no policies until they are
  deployed; under default deny they have no network.
- **Not validated against the Kubernetes schema.** `kubeconform` is not approved yet (PO
  question 7). Trivy's misconfiguration scan (`make sca`) reads these files. A NOLOGIN/role-assertion
  Job waits for the image build and the cluster.
