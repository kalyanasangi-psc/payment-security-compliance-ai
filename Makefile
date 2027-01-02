# Local quality and security gates. The Jenkinsfile runs the same targets (increment 1.1).
SHELL := /bin/bash
# GNU Make 3.81 (macOS) ignores .SHELLFLAGS, so each recipe line must fail fast by itself: every
# loop body ends in `|| exit 1`, piped loops set pipefail and multi-command lines set -e.
.SHELLFLAGS := -eu -o pipefail -c
export PATH := /opt/homebrew/bin:$(PATH)
export JAVA_HOME := $(or $(JAVA_HOME),$(shell /usr/libexec/java_home -v 25 2>/dev/null))
# GNU Make 3.81 (macOS) resolves simple commands without the exported PATH, so tools are explicit.
tool = $(or $(shell PATH="/opt/homebrew/bin:$$PATH" command -v $(1)),$(1))
GITLEAKS := $(call tool,gitleaks)
SEMGREP  := $(call tool,semgrep)
TRIVY    := $(call tool,trivy)
SYFT     := $(call tool,syft)
UV       := $(call tool,uv)
NPM      := $(call tool,npm)
NODE     := $(call tool,node)
DOCKER   := $(call tool,docker)
TESSERACT := $(call tool,tesseract)
TOFU     := $(call tool,tofu)
# Python projects (paths): the services and the shared libraries they depend on by path.
PY_SERVICES := ai-orchestrator evidence-collection security-testing libs/psc-dlp
SDK_GRADLE := cd compliance-pack-sdk && ../backend/gradlew --quiet
PSC_PACK := compliance-pack-sdk/build/install/psc-pack/bin/psc-pack
PACKS := sds-1 sds-2
SBOM_DIR := build/sbom
# The digest-pinned ClamAV image (compose.yaml is the single source).
CLAMAV_IMAGE = $(shell sed -n 's/^ *image: *\([^ ]*clamav[^ ]*@sha256:[0-9a-f]*\) *$$/\1/p' compose.yaml)
DEMO_CLAMD_PORT ?= 13310

.PHONY: help bootstrap ocr-check lint test packs infra-check iac-check db-settings-check secrets sast sca licences sbom docs-check ci parser-image parser-image-hashes clean audit-verify provenance-verify pipeline-demo local local-stop local-reset local-check local-audit demo demo-stop demo-reset demo-check ai-eval ai-eval-simulated testing-images testing-zap testing-check

help:
	@echo "bootstrap  install hooks and dependencies"
	@echo "local      run the product on this machine with sample data: http://localhost:5173"
	@echo "           (simulated AI model; make local AI=claude uses Claude and costs money, see README)"
	@echo "ai-eval    measure the AI with the real model (costs money, see ai-orchestrator/evals)"
	@echo "ai-eval-simulated  check the quality test itself with a made-up model (free)"
	@echo "local-stop | local-reset | local-check  stop it | delete its data (asks) | test it with throw-away data"
	@echo "local-audit     check that nobody changed the audit of the local product (only reads)"
	@echo "testing-zap    load ZAP for the website test: about 1.05 GB from ghcr.io, once"
	@echo "testing-check  security tests in real containers: isolation, stop, ZAP if it is loaded (docker)"
	@echo "packs      psc-pack test/compat and bundle every synthetic pack"
	@echo "ocr-check  Tesseract 5 with eng is installed (required by the evidence tests)"
	@echo "infra-check  infrastructure policy linters and their self-tests (no cloud access)"
	@echo "iac-check  infrastructure code: rules, format, validation, mocked tests (no cloud access)"
	@echo "ci         ocr-check lint test packs infra-check iac-check db-settings-check secrets sast sca licences sbom docs-check"
	@echo "parser-image  build, check, test and scan the image of the parser tasks (Docker; own CI job)"
	@echo "db-settings-check  database settings on a real PostgreSQL (docker)"
	@echo "pipeline-demo  synthetic uploads through scan, parse and DLP (ClamAV in docker, in-memory Core)"

bootstrap:
	git config core.hooksPath .githooks
	$(MAKE) --no-print-directory ocr-check
	cd backend && ./gradlew --quiet help
	for s in $(PY_SERVICES); do (cd $$s && $(UV) sync --quiet) || exit 1; done
	cd frontend && $(NPM) ci --no-fund --no-audit
	cd tools/docs && $(NPM) ci --no-fund --no-audit
	cd tools/licence-gate && $(NPM) ci --no-fund --no-audit
	cd tools/api-types && $(NPM) ci --no-fund --no-audit

# Security testing (ADR-0012 amendment 1). The exact ZAP image is the one of Core's tool register.
ZAP_IMAGE = $(shell sed -n "s/.*image = '\(ghcr.io\/zaproxy[^']*\)'.*/\1/p" backend/src/main/resources/db/migration/V38__security_test_jobs.sql)
testing-images:
	for i in inside practice; do $(DOCKER) build --quiet --target $$i --tag psc-testing-$$i --file security-testing/image/Dockerfile security-testing || exit 1; done
testing-zap:
	@echo "Loading ZAP (Apache-2.0), about 1.05 GB: $(ZAP_IMAGE)"
	$(DOCKER) pull --quiet $(ZAP_IMAGE)
testing-check: testing-images
	cd security-testing && $(UV) run --frozen pytest docker-tests

# Tesseract 5 with the eng traineddata runs OCR in the evidence parse stage (ADR-0010 amd. 4).
# Local: brew install tesseract. CI: pinned tesseract-ocr packages (.github/workflows/ci.yml).
ocr-check:
	@$(TESSERACT) --version 2>&1 | head -1 | grep -Eq '^tesseract v?5\.' || { echo "Tesseract 5 is required (brew install tesseract)"; exit 1; }
	@$(TESSERACT) --list-langs 2>/dev/null | grep -qx eng || { echo "Tesseract eng traineddata is required"; exit 1; }
	@echo "ocr-check: $$($(TESSERACT) --version 2>&1 | head -1)"

lint:
	cd backend && ./gradlew --quiet spotlessCheck checkstyleMain checkstyleTest
	$(SDK_GRADLE) spotlessCheck checkstyleMain checkstyleTest
	for s in $(PY_SERVICES); do (cd $$s && $(UV) run ruff check . && $(UV) run ruff format --check . && $(UV) run mypy src) || exit 1; done
	cd tools/api-types && $(NPM) run --silent check
	cd frontend && $(NPM) run --silent typecheck && $(NPM) run --silent lint && $(NPM) run --silent build -- --logLevel warn
	$(UV) tool run ruff check ci-cd/scripts compliance-packs && $(UV) tool run ruff format --check ci-cd/scripts compliance-packs

test:
	$(SDK_GRADLE) test
	cd backend && ./gradlew --quiet test
	for s in $(PY_SERVICES); do (cd $$s && $(UV) run pytest) || exit 1; done
	cd frontend && $(NPM) test --silent

# Compliance packs (FR-PACK-06, gate 18 static part): validate + lint + regression, compat, bundle.
# Gate 18 report: build/gate-reports/gate-18.json (per-pack compat results, codes only).
packs:
	$(SDK_GRADLE) installDist
	for p in $(PACKS); do $(PSC_PACK) test compliance-packs/$$p 2>/dev/null >/dev/null || { $(PSC_PACK) test compliance-packs/$$p 2>/dev/null; exit 1; }; done
	rm -rf build/gate-reports/gate-18 && mkdir -p build/gate-reports/gate-18
	for p in $(PACKS); do $(PSC_PACK) compat compliance-packs/$$p 2>/dev/null >build/gate-reports/gate-18/$$p.json || { cat build/gate-reports/gate-18/$$p.json; exit 1; }; done
	python3 -I ci-cd/scripts/gate18_report.py build/gate-reports/gate-18 build/gate-reports/gate-18.json
	set -o pipefail; for p in $(PACKS); do $(PSC_PACK) bundle compliance-packs/$$p --out build/packs 2>/dev/null | python3 -I -c 'import json,sys; d=json.load(sys.stdin); print(d["pack"], d["sha256"])' || exit 1; done
	$(PSC_PACK) controls compliance-packs/common-controls/sample.json 2>/dev/null

# Infrastructure policies as reviewed data (increment 1.7 L3, L2): KMS key policies and the tenant-key
# SCP against ADR-0030 (stdlib), and Kubernetes NetworkPolicies against the reviewed flow table
# (ADR-0021; PyYAML from the ai-orchestrator lockfile). No AWS account, cluster or IaC tool needed.
infra-check:
	python3 -I ci-cd/scripts/tests/test_kms_policy_lint.py
	python3 -I ci-cd/scripts/tests/test_gate18_report.py
	python3 -I ci-cd/scripts/kms_policy_lint.py
	python3 -I ci-cd/scripts/tests/test_s3_policy_lint.py
	python3 -I ci-cd/scripts/s3_policy_lint.py
	python3 -I ci-cd/scripts/tests/test_log_archive_policy_lint.py
	python3 -I ci-cd/scripts/log_archive_policy_lint.py
	python3 -I ci-cd/scripts/tests/test_sqs_policy_lint.py
	python3 -I ci-cd/scripts/sqs_policy_lint.py
	python3 -I ci-cd/scripts/tests/test_ecr_policy_lint.py
	python3 -I ci-cd/scripts/ecr_policy_lint.py
	python3 -I ci-cd/scripts/tests/test_scp_policy_lint.py
	python3 -I ci-cd/scripts/scp_policy_lint.py
	python3 -I ci-cd/scripts/tests/test_detection_policy_lint.py
	python3 -I ci-cd/scripts/detection_policy_lint.py
	python3 -I ci-cd/scripts/tests/test_parser_policy_lint.py
	python3 -I ci-cd/scripts/parser_policy_lint.py
	python3 -I ci-cd/scripts/tests/test_parser_image_check.py
	cd ai-orchestrator && $(UV) run --frozen --quiet python -I ../ci-cd/scripts/tests/test_k8s_policy_lint.py
	cd ai-orchestrator && $(UV) run --frozen --quiet python -I ../ci-cd/scripts/k8s_policy_lint.py
	cd ai-orchestrator && $(UV) run --frozen --quiet python -I ../ci-cd/scripts/tests/test_scan_exceptions_lint.py
	cd ai-orchestrator && $(UV) run --frozen --quiet python -I ../ci-cd/scripts/scan_exceptions_lint.py
	tools/test-ca/selftest.sh

# Infrastructure code (ADR-0014, D-22): rules, format, validation and tests with a mocked provider.
# No AWS credentials or calls; the pinned provider is downloaded and checked against the lock file.
iac-check:
	python3 -I ci-cd/scripts/tests/test_iac_lint.py
	python3 -I ci-cd/scripts/tests/test_kms_render_check.py
	python3 -I ci-cd/scripts/iac_lint.py
	ci-cd/scripts/iac-check.sh $(TOFU)

# The database settings of infrastructure/policies/database on a real PostgreSQL (ADR-0024 rev 5). Needs docker.
db-settings-check:
	python3 -I ci-cd/scripts/tests/test_database_parameters_check.py
	python3 -I ci-cd/scripts/database_parameters_check.py $(DOCKER)

secrets:
	cd ai-orchestrator && GITLEAKS="$(GITLEAKS)" $(UV) run --frozen --quiet python -I ../ci-cd/scripts/tests/test_gitleaks_rules.py
	$(GITLEAKS) detect --config ci-cd/gitleaks.toml --redact --no-banner --exit-code 1
	$(GITLEAKS) dir --config ci-cd/gitleaks.toml --redact --no-banner --exit-code 1 .

sast:
	$(SEMGREP) scan --config ci-cd/semgrep/ --error --metrics=off --quiet \
	  --exclude node_modules --exclude .venv --exclude build --exclude dist .

sca:
	$(TRIVY) fs --config ci-cd/trivy.yaml --scanners vuln,misconfig,secret --quiet .

licences:
	cd backend && ./gradlew --quiet cyclonedxBom
	$(SDK_GRADLE) cyclonedxBom
	python3 -I ci-cd/scripts/licence_gate.py frontend tools/docs tools/licence-gate tools/api-types --python $(PY_SERVICES) --cyclonedx backend/build/reports/cyclonedx/application.cdx.json compliance-pack-sdk/build/reports/cyclonedx/bom.json

sbom:
	mkdir -p $(SBOM_DIR)
	cd backend && ./gradlew --quiet cyclonedxBom
	cp backend/build/reports/cyclonedx/application.cdx.json $(SBOM_DIR)/backend.cdx.json
	$(SDK_GRADLE) cyclonedxBom
	cp compliance-pack-sdk/build/reports/cyclonedx/bom.json $(SBOM_DIR)/compliance-pack-sdk.cdx.json
	for u in $(PY_SERVICES) frontend; do $(SYFT) scan dir:$$u -q -o cyclonedx-json=$(SBOM_DIR)/$$(basename $$u).cdx.json || exit 1; done
	@ls -1 $(SBOM_DIR)

docs-check:
	python3 -I tools/requirements/check_aitm.py
	cd tools/docs && $(NODE) check-mermaid.mjs

ci: ocr-check lint test packs infra-check iac-check db-settings-check secrets sast sca licences sbom docs-check
	@echo "make ci: all gates passed"

# The image of the parser tasks (ADR-0010 amendment 14): built, checked, tested in itself, scanned. Not
# pushed or signed. Not part of `ci`: Alpine's updates would stop it (parser-image/README.md, Updating).
# DOCKER_BUILD_FLAGS: e.g. --add-host, where the builder cannot resolve names. PARSER_ARCH: what CI expects.
PARSER_IMAGE := psc-parser
PARSER_DIR := build/parser-image
PARSER_ARCH ?= $(shell $(DOCKER) version --format '{{.Server.Arch}}')
DOCKER_BUILD_FLAGS ?=
# As in modules/parser, without any network.
PARSER_LIMITS := --network none --read-only --cap-drop ALL --security-opt no-new-privileges --ulimit nofile=1024:1024 --memory 4g
parser-image:
	mkdir -p $(PARSER_DIR) $(SBOM_DIR)
	cd evidence-collection && $(DOCKER) build $(DOCKER_BUILD_FLAGS) -f parser-image/Dockerfile --target parser -t $(PARSER_IMAGE) .
	$(DOCKER) save $(PARSER_IMAGE) -o $(PARSER_DIR)/image.tar
	python3 -I ci-cd/scripts/parser_image_check.py $(PARSER_DIR)/image.tar --architecture $(PARSER_ARCH) --apk-database $(PARSER_DIR)/apk-installed
	python3 -I ci-cd/scripts/licence_gate.py --apk $(PARSER_DIR)/apk-installed
	$(TRIVY) image --config ci-cd/trivy.yaml --scanners vuln,secret --quiet --input $(PARSER_DIR)/image.tar
	$(TRIVY) image --config ci-cd/trivy.yaml --scanners vuln --quiet --format json --list-all-pkgs --exit-code 0 --input $(PARSER_DIR)/image.tar --output $(PARSER_DIR)/scan.json
	python3 -I ci-cd/scripts/parser_image_check.py $(PARSER_DIR)/image.tar --scan-report $(PARSER_DIR)/scan.json
	# The scanner must know weaknesses for this Alpine release: with an old libexpat it has to find some.
	mkdir -p $(PARSER_DIR)/old/lib/apk/db $(PARSER_DIR)/old/etc
	sed -n 's/^alpine-release \([0-9.]*\)-r.*/\1/p' evidence-collection/parser-image/packages.lock > $(PARSER_DIR)/old/etc/alpine-release
	sed '/^P:libexpat$$/,/^V:/s/^V:.*/V:2.2.0-r0/' $(PARSER_DIR)/apk-installed > $(PARSER_DIR)/old/lib/apk/db/installed
	code=0; $(TRIVY) rootfs --config ci-cd/trivy.yaml --scanners vuln --quiet --exit-code 7 $(PARSER_DIR)/old > $(PARSER_DIR)/old.txt || code=$$?; [ $$code = 7 ] && grep -q libexpat $(PARSER_DIR)/old.txt || { echo "the scanner finds nothing in an old libexpat (exit code $$code)"; exit 1; }
	$(SYFT) scan docker-archive:$(PARSER_DIR)/image.tar -q -o cyclonedx-json=$(SBOM_DIR)/parser-image.cdx.json
	cd evidence-collection && $(DOCKER) build $(DOCKER_BUILD_FLAGS) -f parser-image/Dockerfile --target test -t $(PARSER_IMAGE)-test .
	# The tests must run on the very files that were checked above.
	layer() { $(DOCKER) image inspect $$1 --format '{{index .RootFS.Layers 0}}'; }; first=$$(layer $(PARSER_IMAGE)) && [ -n "$$first" ] && [ "$$first" = "$$(layer $(PARSER_IMAGE)-test)" ] || { echo "the test image is built on another image"; exit 1; }
	$(DOCKER) run --rm $(PARSER_LIMITS) --entrypoint python $(PARSER_IMAGE)-test -I -S /test/tests/parser_image/compiled.py
	$(DOCKER) run --rm $(PARSER_LIMITS) $(PARSER_IMAGE)-test
	# A wrong start must end with 2, the platform's fault: no settings, root, /work of somebody else.
	for user in 10001:10001 0:0 10002:10002; do code=0; $(DOCKER) run --rm $(PARSER_LIMITS) --user $$user $(PARSER_IMAGE) || code=$$?; [ $$code = 2 ] || { echo "user $$user: exit code $$code"; exit 1; }; done

# The expected package lists of the parser image, to compare with or put into packages.sha256.
parser-image-hashes:
	cd evidence-collection && $(DOCKER) build $(DOCKER_BUILD_FLAGS) -q -f parser-image/Dockerfile --target hashes -t $(PARSER_IMAGE)-hashes .
	mkdir -p $(PARSER_DIR)
	for arch in aarch64 x86_64; do $(DOCKER) run --rm --network none $(PARSER_IMAGE)-hashes cat /lists/$$arch/lib/apk/db/installed > $(PARSER_DIR)/packages-$$arch.txt || exit 1; done
	@$(DOCKER) run --rm --network none $(PARSER_IMAGE)-hashes

# Audit verifier against a running database (ADR-0017 amendment 1); needs PSC_DB_URL,
# PSC_DB_AUDIT_VERIFIER_PASSWORD and PSC_AUDIT_ANCHOR_DIR. CI covers it in AuditMerkleIntegrationTest.
audit-verify:
	cd backend && ./gradlew --quiet auditVerify

# Evidence provenance completeness (release gate 7; V24), read-only as psc_provenance_verifier.
provenance-verify:
	cd backend && ./gradlew --quiet provenanceVerify

# Evidence pipeline demo (increment 1.5c-1): starts the pinned ClamAV and runs synthetic uploads
# through scan, sandboxed parse and DLP against local stores and the in-memory Core intake.
# Not yet against Core's mTLS pipeline listener (Java side in progress).
pipeline-demo:
	@test -n "$(CLAMAV_IMAGE)" || { echo "no pinned clamav image in compose.yaml"; exit 1; }
	set -e; cid=$$($(DOCKER) run -d --rm -p 127.0.0.1:$(DEMO_CLAMD_PORT):3310 \
	  -v $(CURDIR)/evidence-collection/clamav/clamd.conf:/etc/clamav/clamd.conf:ro $(CLAMAV_IMAGE)); \
	trap '$(DOCKER) kill '"$$cid"' >/dev/null' EXIT; \
	cd evidence-collection && $(UV) run python -I -m psc_evidence.pipeline.demo --clamd 127.0.0.1:$(DEMO_CLAMD_PORT) --wait 300

# The product on this machine, with synthetic data (tools/local; README, "Running it locally").
local:
	@PSC_LOCAL_AI="$(AI)" tools/local/local.sh start

local-stop:
	@tools/local/local.sh stop

local-reset:
	@tools/local/local.sh reset

local-check:
	@tools/local/local.sh check

# The guided demonstration: an invented pilot company with data of its own (tools/local/demo/GUIDE.md).
demo demo-stop demo-reset demo-check:
	@tools/local/local.sh $@

# Has anybody changed the audit of the local product since it was sealed? Only reads.
local-audit:
	@tools/local/local.sh audit

# Measures the AI with the real model on invented examples. Costs money: started by a person, never in
# CI. SET=first (three examples, prints the cost) | tuning | held_out; ai-orchestrator/evals/README.md.
SET ?= first
ai-eval:
	cd ai-orchestrator && $(UV) run --frozen python evals/run.py $(SET) \
	  --key-file "$(HOME)/.config/psc-local/anthropic.key" \
	  --spend-file "$(HOME)/.local/state/psc-ai-spend.json" --out "$(CURDIR)/build/ai-eval"

# The whole quality test with a made-up model: free, no key. Every threshold of NFR-AIQ-01 to 12 is checked,
# but the numbers say nothing about the real model.
ai-eval-simulated:
	cd ai-orchestrator && $(UV) run --frozen python evals/run.py all --simulated --out "$(CURDIR)/build/ai-eval"

clean:
	rm -rf build backend/build compliance-pack-sdk/build frontend/dist
