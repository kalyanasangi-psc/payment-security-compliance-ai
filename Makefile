# Local quality and security gates. The Jenkinsfile runs the same targets (increment 1.1).
SHELL := /bin/bash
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
PY_SERVICES := ai-orchestrator evidence-collection
SBOM_DIR := build/sbom

.PHONY: help bootstrap lint test secrets sast sca licences sbom docs-check ci clean

help:
	@echo "bootstrap  install hooks and dependencies"
	@echo "ci         lint test secrets sast sca licences sbom docs-check"

bootstrap:
	git config core.hooksPath .githooks
	cd backend && ./gradlew --quiet help
	for s in $(PY_SERVICES); do (cd $$s && $(UV) sync --quiet); done
	cd frontend && $(NPM) ci --no-fund --no-audit
	cd tools/docs && $(NPM) ci --no-fund --no-audit
	cd tools/licence-gate && $(NPM) ci --no-fund --no-audit

lint:
	cd backend && ./gradlew --quiet spotlessCheck checkstyleMain checkstyleTest
	for s in $(PY_SERVICES); do (cd $$s && $(UV) run ruff check . && $(UV) run ruff format --check . && $(UV) run mypy src); done
	cd frontend && $(NPM) run --silent typecheck && $(NPM) run --silent lint
	$(UV) tool run ruff check ci-cd/scripts && $(UV) tool run ruff format --check ci-cd/scripts

test:
	cd backend && ./gradlew --quiet test
	for s in $(PY_SERVICES); do (cd $$s && $(UV) run pytest); done
	cd frontend && $(NPM) test --silent

secrets:
	$(GITLEAKS) detect --config ci-cd/gitleaks.toml --redact --no-banner --exit-code 1
	$(GITLEAKS) dir --config ci-cd/gitleaks.toml --redact --no-banner --exit-code 1 .

sast:
	$(SEMGREP) scan --config ci-cd/semgrep/ --error --metrics=off --quiet \
	  --exclude node_modules --exclude .venv --exclude build --exclude dist .

sca:
	$(TRIVY) fs --config ci-cd/trivy.yaml --scanners vuln,misconfig,secret --quiet .

licences:
	cd backend && ./gradlew --quiet cyclonedxBom
	python3 -I ci-cd/scripts/licence_gate.py frontend tools/docs tools/licence-gate --python $(PY_SERVICES) --cyclonedx backend/build/reports/cyclonedx/application.cdx.json

sbom:
	mkdir -p $(SBOM_DIR)
	cd backend && ./gradlew --quiet cyclonedxBom
	cp backend/build/reports/cyclonedx/application.cdx.json $(SBOM_DIR)/backend.cdx.json
	for u in $(PY_SERVICES) frontend; do $(SYFT) scan dir:$$u -q -o cyclonedx-json=$(SBOM_DIR)/$$u.cdx.json; done
	@ls -1 $(SBOM_DIR)

docs-check:
	cd tools/docs && $(NODE) check-mermaid.mjs

ci: lint test secrets sast sca licences sbom docs-check
	@echo "make ci: all gates passed"

clean:
	rm -rf build backend/build frontend/dist
