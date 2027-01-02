# Commercial and Open-Source Licensing Dependency Register

| Field | Value |
|---|---|
| Status | **DRAFT — pending legal review** |
| Version | 0.1 · 2026-11-30 |
| Source requirements | §41 (P08-S41), §42, §51, §11; §69 gate 25; CLAUDE.md §3, §7 |

**Not legal advice.** Licence identifiers below come from general knowledge as of drafting and are marked *verify*. Licences change: several projects in this space have moved to AGPL or source-available terms. Confirm each item from the project's current LICENSE file or the vendor's EULA, and record the confirmed version and date before enablement.

Key question for every tool: **may we run it as part of a multi-tenant commercial SaaS on behalf of third parties, and may we ship it inside worker images we operate (or, in future, distribute to customers)?**

## 1. Security testing tools (§41)

| Tool | Category | Licence (verify) | SaaS / service-provider concern | Initial recommendation |
|---|---|---|---|---|
| OWASP ZAP 2.17.1 | DAST / API | Apache-2.0 | Low | **On since M7**, official image `ghcr.io/zaproxy/zaproxy`, pinned by digest, unmodified, as a separate process, for our own practice website. **We do not pass the image on.** Also inside (read from the image 2026-12-30): libraries under LGPL-2.1/3.0, GPL-2.0 (JavaHelp), Artistic, OFL and BSD-style licences (`/zap/license`); Debian 12 with 516 packages under GPL, LGPL, BSD, MIT and others, some files AGPL-3; Firefox (MPL-2.0); OpenJDK 17 (GPL-2.0 with Classpath exception). Running it unmodified for ourselves raises no duty to publish. This is our own reading, not legal advice: confirm before M8, and before any delivery of the image to customers |
| Burp Suite DAST (ex-Enterprise) | DAST | Commercial | Licence must permit testing third-party targets from our SaaS. Per-agent cost. | Customer-owned integration first; own licence only after review |
| Nmap | Network discovery | Nmap Public Source License (NPSL) | NPSL restricts some commercial embedding and redistribution. An OEM licence may be needed for SaaS. **High priority to verify.** | Hold until verified |
| Nessus (Tenable) | Vuln assessment | Commercial EULA | Use on behalf of third parties and MSSP terms differ by product. | Prefer customer-owned Tenable API integration |
| Greenbone / OpenVAS | Vuln assessment | GPL components; feed terms differ (Community vs Enterprise) | Commercial use of the community feed may be restricted. | Verify; likely Enterprise feed needed |
| MobSF | Mobile | GPL-3.0 | Running unmodified as a separate process is generally fine. Distribution triggers GPL obligations. | Candidate; isolate as a separate container |
| Semgrep CE | SAST | Engine LGPL-2.1. **Registry rules have their own licence that may prohibit SaaS/competing use.** | Rules licence is the key risk. | Use engine with self-authored or permissively licensed rules, or customer-owned Semgrep |
| Checkmarx, Veracode | SAST | Commercial | Customer-owned only | Integration via customer API |
| Trivy | SCA / container | Apache-2.0 | Low (vuln DB terms to verify) | Candidate |
| OSV-Scanner | SCA | Apache-2.0 | Low | Candidate |
| Syft | SBOM | Apache-2.0 | Low | Candidate |
| Prowler | Cloud | Apache-2.0 | Low | Candidate (runs with tenant STS creds in worker) |
| Steampipe | Cloud | AGPL-3.0 (verify) | AGPL network-use clause | Avoid unless legal approves |
| Checkov | IaC | Apache-2.0 | Low | Candidate |
| Gitleaks | Secrets | MIT | Low. Must never store found secret values (P09-S49). | Candidate |
| testssl.sh | TLS | GPL-2.0 | Separate-process use | Not used: our own check replaces it (M7) |
| JADX | Reverse engineering | Apache-2.0 | Customer authorization for reverse engineering their app | Specialist workflow only |
| Ghidra | Reverse engineering | Apache-2.0 | Same | Specialist workflow only |

## 2. Platform components (§11, §29, §51)

| Component | Licence (verify) | Note |
|---|---|---|
| LangGraph (library) | MIT | The hosted LangGraph Platform/LangSmith is commercial and **not** required (CLAUDE.md §3) |
| LlamaIndex | MIT | Optional (U-03) |
| Docling | MIT | Model weights may carry their own licences; verify |
| BGE-M3 | MIT | Self-host on GPU/CPU, or use Bedrock-hosted embedding instead; data-egress trade-off |
| pgvector | PostgreSQL licence | — |
| Drools | Apache-2.0 | — |
| OPA | Apache-2.0 | — |
| Pydantic | MIT | — |
| Microsoft Presidio | MIT | — |
| NeMo Guardrails | Apache-2.0 | Evaluate value vs complexity |
| Guardrails AI | Apache-2.0 | Hub validators have mixed licences |
| LLM Guard | MIT | — |
| ClamAV | GPL-2.0 | **Exception approved 2026-12-07 (product owner, increment 1.5c):** unmodified official upstream image `clamav/clamav-debian` (multi-architecture build of the same release; `clamav/clamav` is published for amd64 only), pinned by digest (1.5.1), run as a separate process reached over the clamd socket; never linked, modified or bundled into our artefacts; source available upstream (GPL §3 offer recorded with the image reference). Signature databases (Cisco Talos) used under their published terms. Entry in `ci-cd/licence-exceptions.json` |
| Promptfoo | MIT | Dev/CI evaluation |
| Ragas | Apache-2.0 | Dev/CI evaluation |
| DeepEval | Apache-2.0 | Dev/CI evaluation |
| Spring Boot / Spring Security | Apache-2.0 | — |
| React | MIT | Enterprise UI library to be chosen (licence check, e.g. MUI X Pro is commercial) |
| Jenkins | MIT | Plugins vary |
| Terraform | **BUSL-1.1** since v1.6 (verify) | BUSL restricts offering competing services; internal IaC use is generally fine. **Not used:** OpenTofu (MPL-2.0) approved instead, 2026-12-22 (ADR-0014, D-22). |
| OpenTofu CLI 1.13.12 | MPL-2.0 | Build tool, unmodified, not distributed (ADR-0014). MPL is allowed with notice, pending the general legal confirmation |
| OpenTofu/Terraform AWS provider 6.75.0 | MPL-2.0 | Downloaded by `make iac-check`, checked against the committed lock file; not distributed |

## 3. Model providers and cloud services

| Service | Terms to verify |
|---|---|
| AWS Bedrock — Anthropic Claude | Bedrock service terms; model EULA; data not used for training; regional availability; cross-region inference profiles (which can move data across regions); abuse-monitoring retention |
| Direct Anthropic API | Approved 2026-12-29 for the local product with synthetic data only (ADR-0004 amendment 2); the provider's commercial terms are accepted by the owner of the account. Otherwise disabled |
| OpenAI | Disabled pending approval (REQUIREMENTS_REVIEW C-01) |
| AWS penetration testing policy | Testing *from* AWS against customer targets, and testing customers' AWS resources: verify the current AWS policy on permitted services and simulated events (§45 "Compliance with cloud provider testing policies") |

## 4. Actions

1. Legal review of Nmap NPSL, Semgrep rules licence, Greenbone feed, Burp/Nessus service-provider terms and Terraform BUSL. These are the highest-impact items.
2. Record the confirmed licence, version and review date per tool in the Security Tool Capability Registry (§41 "Licensing requirements"). Since V53 the registry names the use (`own_practice_website` or `customer_systems`). Both tools that are on stand there for the practice website only, as approved with the M7 plan; the legal confirmation for customers' systems is still open.
3. CI licence-compliance gate (§66) uses this register as its allowlist.

## 5. Development tooling and dependency licence policy (increment 1.1, 2026-11-30)

| Tool | Licence (from package metadata) | Use |
|---|---|---|
| Homebrew | BSD-2-Clause | Package manager (workstation) |
| Eclipse Temurin 25 | GPL-2.0 with Classpath Exception | JDK |
| Node.js 26 | MIT | Frontend and docs tooling runtime |
| uv | MIT OR Apache-2.0 | Python toolchain |
| Gitleaks | MIT | Secret scanning |
| Semgrep CE | LGPL-2.1 (engine) | SAST with **self-authored rules only** (`ci-cd/semgrep/`); registry rules not used until their licence is verified |
| Trivy | Apache-2.0 | SCA, misconfiguration and secret scanning |
| Syft | Apache-2.0 | SBOM (Python, frontend) |
| CycloneDX Gradle plugin | Apache-2.0 | SBOM with licences (backend) |
| Colima | MIT | Local container runtime (Docker Desktop not used — subscription terms) |
| Docker CLI | Apache-2.0 | Container client |
| Mermaid CLI | MIT (bundles Chromium via Puppeteer, Apache-2.0) | Diagram render check |
| license-checker-rseidelsohn, pip-licenses | BSD-3-Clause, MIT | Licence gate readers |

**Licence gate policy** (`ci-cd/licence-policy.json`, enforced by `make licences`):
- **Allowed:** permissive licences (MIT, BSD, Apache-2.0, ISC, PSF, Unlicense, CC0, Zlib, …) plus OFL-1.1 and CC-BY-3.0/4.0 (fonts and data files in tooling).
- **Allowed with notice — pending legal confirmation:** weak copyleft used unmodified as separate libraries (EPL-1.0/2.0, LGPL-2.1, MPL-2.0, GPL-2.0 with Classpath Exception). Current runtime cases: logback (EPL-2.0 OR LGPL-2.1), jakarta.annotation-api (EPL-2.0 OR GPL-2.0-with-CE), lightningcss (MPL-2.0, frontend build), pathspec (MPL-2.0, Python dev). Licence notices must ship with distributed artefacts.
- **Restricted (fail in shipped code, warning in internal tooling):** strong copyleft (GPL without exception, LGPL-3.0, EUPL, OSL, CDDL).
- **Forbidden (always fail):** AGPL, SSPL, BUSL-1.1, Commons Clause, non-commercial Creative Commons.
- **Unknown licences fail** unless an exception with reason and approver is added to `ci-cd/licence-exceptions.json`.

## 6. Increment 1.2b additions (2026-12-01)

| Component | Version | Licence | Scope | Note |
|---|---|---|---|---|
| com.webauthn4j:webauthn4j-core (+ -core-async, -metadata, -appattest) | 0.32.0.RELEASE | Apache-2.0 | Runtime | WebAuthn verification (ADR-0032) |
| org.jetbrains:annotations | 26.1.0 | Apache-2.0 | Compile-only | Nullability annotations in webauthn4j signatures |
| software.amazon.awssdk: s3, rds, secretsmanager, url-connection-client and their modules | 2.61.7 | Apache-2.0 | Runtime | AWS library, added 2026-12-26 for the audit anchors (ADR-0017 amendment 5); `rds` added 2026-12-28 for the batcher's login token (amendment 6), `secretsmanager` the same day for the job that sets up the database (ADR-0024 rev 6). Brings org.reactivestreams:reactive-streams 1.0.4 (MIT-0). Netty, Apache HTTP and aws-crt are excluded |
| com.webauthn4j:webauthn4j-test | 0.32.0.RELEASE | Apache-2.0 | Test | Emulated authenticator |
| org.bouncycastle:bcprov / bcpkix / bcutil (jdk18on) | 1.86 | MIT text (POM names it "Bouncy Castle Licence") | Test | Transitive of webauthn4j-test; recorded as approved per-package exceptions in `ci-cd/licence-exceptions.json` (product owner, 2026-12-01); production use needs a new review |

## 7. Increment 1.4 additions (2026-12-01)

| Component | Version | Licence | Scope | Note |
|---|---|---|---|---|
| dev.cel:cel (+ common, compiler, runtime, protobuf, v1alpha1) | 0.15.0 | Apache-2.0 | Runtime | CEL rules runtime (ADR-0007 amendment 1) |
| com.google.guava, com.google.protobuf:protobuf-java, org.antlr:antlr4-runtime | as locked | Apache-2.0 / BSD-3-Clause | Runtime | Transitive of cel-java; passed the licence gate |
| com.google.re2j:re2j | 1.8 | "Go License" = BSD-3-Clause text | Runtime | Transitive of cel-java; **approved per-package exception** (product owner, 2026-12-01) in `ci-cd/licence-exceptions.json` |
| com.networknt:json-schema-validator | 3.0.9 | Apache-2.0 | Runtime (SDK) | Pack schema validation; remote fetching disabled |
| org.assertj:assertj-core | 3.27.7 | Apache-2.0 | Test | 3.27.6 rejected by the SCA gate (CVE-2026-24400) |

The licence gate skips first-party components (`com.psc` group, e.g. the composite-build pack SDK), as it already does for own npm and Python packages.

## 8. Increment 1.6b additions — AI service (2026-12-09)

Direct runtime dependencies of `ai-orchestrator`, pinned exactly in `ai-orchestrator/pyproject.toml` (locked in `uv.lock`); product-owner decisions 2026-12-08 (minimal set, no LGPL) and 2026-12-09 (Starlette + Uvicorn). Licences read from the installed package metadata by the licence gate (`ci-cd/scripts/licence_gate.py --python ai-orchestrator`: 0 not allowed). `boto3` is **not** a dependency: the Bedrock adapter stays disabled until B-03.

| Component | Version | Licence | Scope | Note |
|---|---|---|---|---|
| langgraph (+ langgraph-checkpoint 4.3.2, langgraph-prebuilt 1.1.3, langgraph-sdk 0.4.14) | 1.3.0 | MIT | Runtime | Graph runtime (ADR-0003). OSS library only; LangGraph Platform not used. The SDK package is an unused transitive dependency |
| langchain-core (+ langchain-protocol 0.0.22) | 1.9.2 | MIT | Runtime | Required by langgraph |
| langsmith | 0.16.10 | MIT | Runtime (transitive) | Pulled in by langchain-core; **tracing disabled**: the server removes LangSmith keys and forces tracing off before import (ADR-0013 rev 3; test `test_tracing_sdks_are_switched_off`). Not called by our code |
| pydantic (+ pydantic-core 2.50.5, annotated-types, typing-inspection) | 2.14.4 | MIT | Runtime | Typed tool and gateway contracts |
| cryptography (+ cffi MIT-0, pycparser BSD-3-Clause) | 51.0.1 | Apache-2.0 OR BSD-3-Clause | Runtime | AES-256-GCM checkpoint encryption, certificate checks |
| pg8000 (+ scramp MIT-0, asn1crypto MIT) | 1.31.8 | BSD-3-Clause | Runtime | Pure-Python PostgreSQL driver (checkpoint database; psycopg's LGPL avoided) |
| starlette | 1.10.0 | BSD-3-Clause | Runtime | Runtime API |
| uvicorn (+ h11 MIT, click BSD-3-Clause) | 0.56.0 | BSD-3-Clause | Runtime | ASGI server, TLS 1.3; plain `uvicorn` (no `[standard]` extras) |
| Transitives of langgraph/langsmith: httpx, httpcore (BSD-3-Clause), anyio, sniffio, idna, urllib3, charset-normalizer, requests-toolbelt, ormsgpack, xxhash, zstandard, uuid-utils, jsonpatch, jsonpointer, pyyaml, tenacity, websockets, requests, distro, truststore, tzdata, python-dateutil | as locked | MIT / BSD / Apache-2.0 | Runtime (transitive) | Passed the licence gate |
| anthropic (+ docstring-parser 0.18.0 MIT, jiter 0.21.0 MIT, opentelemetry-api 1.46.2 Apache-2.0, httpx2 2.18.1 BSD-3-Clause) | 2.25.0 | Apache-2.0 | Runtime, `local` and `test` profiles only | Added 2026-12-29 (ADR-0004 amendment 2). OpenTelemetry is switched off in our client. Six files of the package are skipped by Trivy's secret scan (`ci-cd/trivy.yaml`): their help text names a "service_account" type; read one by one, no key in them |
| orjson | 3.13.0 | MPL-2.0 AND (Apache-2.0 OR MIT) | Runtime (transitive) | Ships MPL-2.0-licensed parts; MPL-2.0 is *allowed with notice* in the policy. The gate's expression parser reports it as allowed; recorded here as a notice item for legal review |
| certifi | 2026.11.20 | MPL-2.0 | Runtime (transitive) | Allowed with notice (unmodified CA bundle); not used for our own TLS (internal CA files only) |

Test-only tooling unchanged (pytest, ruff, mypy; pathspec MPL-2.0 notice as before). Synthetic PostgreSQL for the checkpoint tests uses the digest-pinned `postgres` image already in `compose.yaml`.

## 9. Increment 1.5c-2 (local) additions — parsing and OCR (2026-12-10)

Product-owner decision 2026-12-10 (minimal stack instead of Docling; evaluation in `EVALUATION_PARSING_OCR.md`).

| Component | Version | Licence | Scope | Note |
|---|---|---|---|---|
| pypdf | 7.3.1 | BSD-3-Clause | Runtime (evidence-collection) | Pure Python, no transitive packages on Python 3.13; pinned in `evidence-collection/pyproject.toml` and `uv.lock`; passed the licence gate |
| Tesseract OCR | 5.5.5 (local, Homebrew); 5.3.4-1build5 (CI, Ubuntu 24.04 `tesseract-ocr`) | Apache-2.0 | Runtime system binary | Separate process, not linked; Leptonica (BSD-2-Clause) and image libraries come with the package |
| Tesseract `eng` traineddata | 1:4.1.0-2 (CI `tesseract-ocr-eng`) | Apache-2.0 | Runtime data | English only |


## 10. Increment 1.5c-2 additions — S3 and SQS adapters (2026-12-25)

Product-owner decision 2026-12-25 (ADR-0010 amendment 11). Pinned in `evidence-collection/pyproject.toml` and `uv.lock`; passed the licence gate.

| Component | Version | Licence | Scope | Note |
|---|---|---|---|---|
| botocore | 1.45.8 | Apache-2.0 | Runtime (evidence-collection) | AWS client library; `boto3` is not used at run time |
| jmespath (MIT), python-dateutil (BSD-3-Clause), tzdata (Apache-2.0), urllib3 (MIT) | as locked | as named | Runtime (transitive of botocore) | — |
| moto | 5.2.7 | Apache-2.0 | Tests only | Since 2026-12-26 also as the image `motoserver/moto`, pinned by digest, for Core's tests (ADR-0017 amendment 5); it is pulled, not passed on. AWS emulator, with boto3, cryptography, requests, werkzeug, responses, xmltodict and others as locked |
| flask, flask-cors | 3.1.3, 6.0.5 | BSD-3-Clause, MIT | Tests only | For moto's HTTP server. Its `server` extra is not used: it brings many more packages, one (`regex`) outside the licence policy |
| certifi | 2026.11.20 | MPL-2.0 | Tests only (transitive of requests) | Allowed with notice |

## 11. The parser image (2026-12-25)

Product-owner decision 2026-12-25 (ADR-0010 amendment 14). 29 unmodified Alpine 3.25 packages; versions in `evidence-collection/parser-image/packages.lock`, checked by
`licence_gate.py --apk`. The exceptions are recorded per version in `ci-cd/licence-exceptions.json`. **Pending the general legal confirmation. They cover running
the image ourselves, not handing it to customers.**

| Packages | Licence | Note |
|---|---|---|
| libgcc, libstdc++, libgomp | GPL-3.0-or-later with the GCC Runtime Library Exception 3.1 | Exception by approval; Alpine's field omits the GCC exception. Texts read in GCC's sources |
| xz-libs | 0BSD for liblzma, the only content | Exception by approval; the GPL and LGPL parts are tools that are not in the package |
| libbz2, libpng, libjpeg-turbo, tiff, leptonica | bzip2, PNG Reference Library 2, IJG with BSD-3-Clause and Zlib, libtiff, BSD-2-Clause | Permissive; exceptions because the gate does not know the names. Texts read in the packages' headers or upstream |
| ca-certificates-bundle | MPL-2.0 AND MIT | Allowed with notice |
| The other 19 (Python, OpenSSL, musl, Tesseract and others) | MIT, BSD, Apache-2.0, PSF-2.0, Zlib | Allowed |

## 12. Libraries of the portal (2026-12-28)

Approved by the product owner with the plan for the local start.

| Package | Version | Licence | Use | Status |
|---|---|---|---|---|
| react-router | 8.5.5 | MIT | Portal, delivered to browsers | Allowed |
| axe-core | 4.14.1 | MPL-2.0 | Accessibility tests only | Allowed with notice |
| playwright-core | 1.66.1 | Apache-2.0 | Browser test on a developer machine only; uses the installed Google Chrome, downloads no browser | Allowed |
| openapi-typescript | 7.13.0 | MIT | Development only (`tools/api-types`) | Allowed |
