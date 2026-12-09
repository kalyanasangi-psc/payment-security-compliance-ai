#!/usr/bin/env python3
"""Build the Requirement Traceability Matrix (master §73) from REQUIREMENT_INVENTORY.csv.

Every inventory statement gets one RTM row. Mapping is by section (and, for §5, §8 and §68,
by subsection or lead-in) to the Phase 0 design artefacts. Row-level refinement happens in
later phases; this script is the reproducible baseline.

Usage: python3 tools/requirements/build_rtm.py documentation/requirements/REQUIREMENT_INVENTORY.csv \
           > documentation/requirements/REQUIREMENT_TRACEABILITY_MATRIX.csv
"""
import csv
import sys

# section -> (category, priority, component, module, api_or_workflow, data_model, security_controls,
#             milestone, tests, acceptance, bucket, status, dependencies, approval)
F = "Mandatory architecture foundation"
MVP = "PCI DSS MVP"
COM = "Initial commercial release"
PACKS = "Additional Compliance Standard Packs"
ADV = "Advanced enterprise capabilities"
FUT = "Future extensions"
D = "Designed (Phase 0 draft)"

S = {
 1: ("Product", "Must", "Platform", "—", "—", "—", "—", "Phase 0", "—", "PRD §1", F, D, "—", "Checkpoint B"),
 2: ("Product", "Must", "Platform", "—", "—", "—", "SA §1", "Phase 0", "—", "PRD §1, §3", F, D, "—", "Checkpoint B"),
 3: ("Product", "Must", "Platform", "—", "—", "—", "—", "Phase 0", "—", "PRD §5", F, D, "—", "Checkpoint B"),
 4: ("Product journey", "Must", "Core + AI", "assessment-lifecycle", "D06 lifecycle", "Assessment, Assessment Version", "ADR-0025", "Phase 2", "E2E journey suite", "PRD §6, AC-01…AC-29", MVP, D, "—", "Checkpoint B"),
 6: ("Pack", "Could", "Pack framework", "pack-registry", "—", "Pack Version", "—", "Post-roadmap", "Pack compatibility suite", "FR-PACK-08", FUT, "Deferred — extensibility only", "Future standards sources", "Product owner"),
 7: ("Pack framework", "Must", "Core", "pack-registry, rules-runtime", "Admin pack API", "Pack Version, Requirement, Rule Version", "ADR-0015, ADR-0025", "Phase 1", "SDK CLI, compatibility, regression", "FR-PACK-01…11", F, D, "—", "Checkpoint B"),
 9: ("Architecture", "Must", "All units", "—", "D02", "—", "ADR-0020", "Phase 0", "Architecture review", "HLD §4", F, D, "—", "Checkpoint B (deviations D-1…D-11)"),
 10: ("Architecture", "Must", "All units", "—", "—", "—", "ADR-0021", "Phase 1", "Architecture tests", "NFR-MNT-01/02", F, D, "—", "Checkpoint B"),
 11: ("Technology", "Must", "All units", "—", "—", "—", "ADR-0004…0016", "Phase 1", "—", "HLD §5, §7", F, D, "ADR-0006, ADR-0014 open; licences", "Checkpoint B (ADR-0011 deviation)"),
 12: ("AI", "Must", "AI service", "llm-gateway", "Gateway contract (LLD §5.4)", "Model Configuration, Prompt Version", "ADR-0004, ADR-0024", "Phase 1", "Gateway tests, AI eval", "FR-AI-06…09", F, D, "B-03 geography", "Model provider approval"),
 13: ("Engine", "Must", "Core", "architecture-model", "Architecture APIs", "Architecture Version, Component, Customer Fact", "ADR-0019", "Phase 2", "Architecture suite", "FR-ARCH-01…07", MVP, D, "—", "—"),
 14: ("Engine", "Must", "Core + AI", "compliance-intelligence", "Graph 2", "Scope Decision, Applicability Decision", "Guards G7–G9", "Phase 2", "Scope/applicability eval", "FR-SCOPE, FR-APPL", MVP, D, "B-01 pack content", "Expert review of rules"),
 15: ("Engine", "Must", "Core", "coverage", "getCoverage", "Requirement Status", "Guard G12", "Phase 2", "Coverage tests", "FR-COV-01…04, NFR-AIQ-01", MVP, D, "B-01", "—"),
 16: ("Engine", "Must", "Core + AI", "rules-runtime (technical rule sets)", "Graph 4", "Rule Version", "C-06", "Phase 2+ per pack", "Analyzer suites", "FR-TI-01…04", MVP, D, "B-01, specialists", "Expert review"),
 17: ("Engine", "Must", "Core + Evidence", "evidence-planning", "Graph 3, evidence APIs", "Evidence Requirement", "ADR-0010", "Phase 2", "Evidence planning eval", "FR-EVP-01…05", MVP, D, "B-01", "—"),
 18: ("Engine", "Must", "Core + AI", "test-planning, test-catalogue", "Graph 3", "Security Test Plan", "ADR-0022", "Phase 2", "Test planning eval", "FR-STP-01…04", MVP, D, "B-01", "—"),
 19: ("Engine", "Must", "Testing service + workers", "authorization, job-manager", "Testing APIs", "Security Test Job", "ADR-0012", "Phase 4a", "Testing suites", "FR-TEST", COM, D, "Licences, AWS pen-test policy", "Testing approvals"),
 20: ("Engine", "Must", "Core + AI", "validation", "Graph 4", "Requirement Status", "Guards G1–G4", "Phase 2", "Validation eval", "FR-VAL-01…06", MVP, D, "B-01", "—"),
 21: ("Engine", "Must", "Core + Evidence", "evidence-metadata, audit", "Evidence APIs", "Evidence Provenance", "ADR-0017", "Phase 1–3", "Provenance tests, Merkle verifier", "FR-PROV-01…05", MVP, D, "—", "—"),
 22: ("Engine", "Must", "Core + AI", "verification", "Verification graph", "Verification Result", "ADR-0025", "Phase 2", "Verification tests", "FR-VER-01…03", MVP, D, "—", "—"),
 23: ("Engine", "Must", "Core", "reporting", "Report APIs", "Report", "ADR-0023", "Phase 2", "Report tests", "FR-REP-01…07", MVP, D, "Template rights (C-09)", "—"),
 24: ("Engine", "Should", "Core + AI", "continuous", "Event runs", "Outbox Event", "ADR-0025", "Phase 7", "Continuous suite", "FR-CONT-01…04", ADV, D, "—", "—"),
 25: ("AI", "Must", "AI service", "graphs", "D06", "Chat Message, Customer Fact", "ADR-0003", "Phase 1–2", "Agent node tests, AI eval", "FR-AI-01, FR-DISC", F, D, "—", "—"),
 26: ("AI", "Must", "Core + AI", "assessment-lifecycle", "D06, LLD §4", "Assessment Version", "ADR-0025", "Phase 2", "Workflow tests", "FR-AI-02, FR-ASM-07", F, D, "—", "Checkpoint B (D-2, D-11)"),
 27: ("AI", "Must", "AI service", "graphs, run coordinator", "LLD §5.1", "Assessment Version", "ADR-0003, ADR-0026", "Phase 1", "Fault-injection suite", "FR-AI-03…05, NFR-AVL-06/07", F, D, "—", "—"),
 28: ("Knowledge", "Must", "Core", "retrieval, knowledge", "Search tools", "Knowledge Document, Evidence Chunk", "ADR-0005", "Phase 1", "Retrieval eval", "FR-KNOW-01", F, D, "B-01", "—"),
 29: ("Knowledge", "Must", "Core + AI", "retrieval", "Search tools", "Evidence Chunk", "ADR-0005, ADR-0006", "Phase 1", "Retrieval eval, leakage suite", "FR-KNOW-03…06", F, D, "ADR-0006", "—"),
 30: ("Knowledge", "Must", "Core", "knowledge, pack-registry", "Admin APIs", "Knowledge Document", "ADR-0025", "Phase 1 (lifecycle), 7 (change impact)", "Knowledge tests", "FR-KNOW-02, -05, -07", F, D, "B-01", "Knowledge approval"),
 31: ("Rules", "Must", "Core", "rules-runtime", "validate_compliance_rule", "Rule Version, Rules Runtime Version", "ADR-0007", "Phase 1", "Rule regression", "FR-RULE-01…06", F, D, "LLD-O1", "Expert approval of rules"),
 32: ("Multi-standard", "Should", "Core", "common-controls", "—", "Common Control, Requirement Mapping", "ADR-0025", "Phase 7", "Reuse tests", "FR-MULTI-01…04", ADV, D, "B-06", "Expert review of mappings"),
 33: ("Status model", "Must", "Core", "transition", "Proposal APIs", "Requirement Status", "ADR-0025", "Phase 1", "Guard tests", "FR-ASM-03…05", F, D, "—", "—"),
 34: ("Evidence", "Must", "Evidence", "collectors", "Collector interface", "Connection", "ADR-0023", "Phase 1 (interface), 3", "Collector conformance", "FR-COL-01", COM, D, "—", "—"),
 35: ("Evidence", "Must", "Evidence", "ingestion pipeline", "Upload APIs", "Evidence Version", "ADR-0010", "Phase 1", "Malicious file + DLP corpus", "FR-ING-01…09", MVP, D, "AR-37 evaluations", "—"),
 36: ("Evidence", "Must", "Evidence", "collectors (AWS)", "request_collection", "Connection, Evidence Version", "ADR-0023", "Phase 3", "Confused-deputy suite", "FR-COL-03, -04", COM, D, "—", "Customer environment access approval"),
 37: ("Evidence", "Must", "Evidence", "collectors (Git/CI)", "request_collection", "Connection", "ADR-0023", "Phase 3", "Collector suite", "FR-COL-05, FR-ING-08", COM, D, "—", "Source-code ingestion approval"),
 38: ("Evidence", "Should", "Evidence", "collectors (documents)", "request_collection", "Connection", "ADR-0023", "Phase 3+", "Collector suite", "FR-COL-06", COM, D, "—", "—"),
 39: ("Evidence", "Must", "Evidence", "collectors", "Collector interface", "Evidence Collection Job", "ADR-0023", "Phase 3", "Collector conformance", "FR-COL-02, -07…09", COM, D, "—", "—"),
 40: ("Testing", "Must", "Core", "test-catalogue", "—", "Security Test Definition", "ADR-0022", "Phase 2 (data), 4a", "Catalogue tests", "FR-TEST-01", COM, D, "B-01", "—"),
 41: ("Testing", "Must", "Core", "tool-registry", "get_available_security_tools", "Security Tool", "LICENSING_REGISTER", "Phase 2 (data), 4a", "Licence gate", "FR-TEST-02", COM, D, "Tool licences", "Licence approval"),
 42: ("Testing", "Must", "Workers", "adapters", "Adapter interface (LLD §9.3)", "Security Test Job", "ADR-0012", "Phase 4a", "Adapter tests", "FR-TEST-03", COM, D, "—", "—"),
 43: ("Testing", "Must", "Testing service + workers", "job-manager, worker manager", "D11", "Security Test Job", "ADR-0012", "Phase 4a", "Worker isolation suite", "FR-TEST-07, -16", COM, D, "HLD-O6", "Active testing approval"),
 44: ("Testing", "Must", "Testing account", "network", "D17", "—", "ADR-0012", "Phase 4a/4b", "Network isolation suite", "FR-TEST-06…10", COM, D, "—", "Active testing approval"),
 45: ("Testing", "Must", "Core + testing", "authorization", "Authorization APIs", "Security Test Authorization", "ADR-0022", "Phase 4a", "Authorization suite", "FR-TEST-04, -05, -14, -15", COM, D, "B-05", "Intrusive testing approval"),
 46: ("Testing", "Must", "Core", "result intake", "get_security_test_results", "Security Test Result", "ADR-0010", "Phase 4a", "Result tests", "FR-TEST-11…13", COM, D, "—", "—"),
 47: ("Security", "Must", "All units", "tenancy, identity-access", "All APIs", "Tenant, Membership", "ADR-0008, ADR-0021", "Phase 1", "Isolation suite", "FR-TEN, FR-IAM, NFR-SEC-01", F, D, "—", "—"),
 48: ("Security", "Must", "Core", "identity-access", "Token exchange, reviews", "User, Role, Membership", "ADR-0009", "Phase 1", "Permission matrix", "FR-IAM-01…09", F, D, "—", "—"),
 49: ("Security", "Must", "All units", "DLP service", "Upload, chat", "Evidence Version", "ADR-0010, ADR-0027", "Phase 1", "DLP corpus", "FR-ING-04…09, NFR-PRV", F, D, "HLD-O9", "Platform TPSP scope assessment"),
 50: ("Security", "Must", "Core + AI", "guardrails", "D15", "Audit Event", "ADR-0025", "Phase 1", "Guardrail suite", "FR-GRD-01…06", F, D, "—", "—"),
 51: ("Security", "Must", "AI + Evidence", "ai-guardrails", "D15", "—", "ADR-0010, ADR-0018", "Phase 1", "Injection suite", "FR-GRD-01, -02, -05", F, D, "AR-37 evaluations", "—"),
 52: ("Security", "Must", "Core", "compliance-guardrails", "Transition service", "Requirement Status", "ADR-0025", "Phase 1–2", "Guard tests", "FR-GRD-03, -04, -06", F, D, "—", "—"),
 53: ("Security", "Must", "All units", "—", "—", "—", "SECURITY_ARCHITECTURE", "Phase 1", "Pen test, CIS benchmark", "NFR-SEC", F, D, "SA-O1 review", "Independent security review"),
 54: ("Portal", "Must", "Web portal", "customer area", "OpenAPI (all tags)", "—", "ADR-0016", "Phase 1–2", "UI E2E, WCAG checks", "PRD F-xx, NFR-UX", MVP, D, "—", "—"),
 55: ("Portal", "Must", "Web portal + Core", "assessor area, review-approval", "Review APIs", "Membership, Approval", "ADR-0009", "Phase 5 (core), 8", "Assessor E2E", "FR-ASR-01…05", COM, D, "B-02", "—"),
 56: ("Commercial", "Must", "Core", "commercial", "Admin APIs", "Subscription, Entitlement, Usage Record", "ADR-0026", "Phase 1 (metering), 8", "Commercial tests", "FR-COM-01…04", COM, D, "M-09 billing ADR", "Commercial terms"),
 57: ("Reporting", "Must", "Core", "reporting", "Report APIs", "Report, Compliance Finding", "ADR-0023", "Phase 2", "Report tests", "FR-REP-01…07", MVP, D, "C-09 rights", "—"),
 58: ("Continuous", "Should", "Core", "continuous", "Event model", "Outbox Event", "ADR-0002, ADR-0025", "Phase 7", "Event tests", "FR-CONT-01…04", ADV, D, "—", "—"),
 59: ("Data", "Must", "Core", "all modules", "—", "DATA_MODEL (all)", "ADR-0008", "Phase 1", "Migration tests", "DATA_MODEL §2", F, D, "DM-O1…O4", "Migration review"),
 60: ("API", "Must", "Core + AI", "all modules", "openapi-core.yaml, agent-tools.json", "—", "ADR-0018", "Phase 1", "Contract tests", "FR-API-01…04", F, D, "—", "Shared contract approval"),
 61: ("NFR", "Must", "All units", "—", "—", "—", "—", "Phase 1–8", "Performance, load, resilience", "NFRS §2–§11", F, D, "Targets need approval", "Checkpoint B (targets)"),
 62: ("Operations", "Must", "All units", "audit, observability", "—", "Audit Event, LLM Trace", "ADR-0013, ADR-0017", "Phase 1", "Alert drills", "NFR-OBS-01…06", F, D, "—", "—"),
 63: ("Methodology", "Must", "Development", "—", "—", "—", "—", "Phase 0–1", "—", "DEV_SUBAGENTS", F, D, "—", "Checkpoint B"),
 64: ("Methodology", "Must", "Development", "—", "—", "—", "—", "Phase 1", "Architecture tests", "HLD §5", F, D, "—", "Checkpoint B"),
 65: ("Quality", "Must", "Development", "—", "—", "—", "—", "Phase 1", "All suites", "TEST_STRATEGY", F, D, "—", "—"),
 66: ("Quality", "Must", "CI/CD", "ci-cd", "D23", "—", "ADR-0015", "Phase 1", "CI gates", "NFR-MNT-05/07, NFR-SEC-10", F, D, "ADR-0014", "—"),
 67: ("Quality", "Must", "AI eval", "evaluation-datasets", "—", "—", "—", "Phase 1–2", "AI eval suites", "NFRS §8", F, D, "B-01, B-02", "Expert-reviewed datasets"),
 69: ("Release", "Must", "Programme", "—", "—", "—", "SA §7", "Per release", "Gate evidence", "RELEASE_GATES", COM, D, "B-02", "Release approval"),
 70: ("Release", "Must", "Programme", "—", "—", "—", "—", "Per phase", "Acceptance suites", "PRD §9", COM, D, "—", "Release approval"),
 71: ("Deliverable", "Must", "Programme", "—", "—", "—", "—", "Phase 0", "Document review", "APPROVAL_DECISIONS", F, D, "—", "Checkpoint B"),
 72: ("Deliverable", "Must", "Programme", "—", "—", "—", "—", "Phase 0", "Mermaid render check", "diagrams/README", F, D, "—", "Checkpoint B"),
 73: ("Deliverable", "Must", "Programme", "—", "—", "—", "—", "Phase 0", "RTM coverage check", "This RTM", F, D, "—", "Checkpoint B"),
 74: ("Principle", "Must", "All units", "—", "—", "—", "SECURITY_ARCHITECTURE", "All phases", "Reviews", "CLAUDE.md", F, D, "—", "—"),
 75: ("Instruction", "Must", "Programme", "—", "—", "—", "—", "Phase 0", "—", "IMPLEMENTATION_STATUS", F, D, "—", "Checkpoint B"),
 76: ("Instruction", "Must", "Programme", "—", "—", "—", "—", "Phase 1+", "—", "ROADMAP", F, D, "—", "Checkpoint B"),
 77: ("Instruction", "Must", "Programme", "—", "—", "—", "—", "All phases", "—", "PRD §1", F, D, "—", "—"),
 0: ("Product", "Must", "Platform", "—", "—", "—", "—", "Phase 0", "—", "PRD §1", F, D, "—", "—"),
}

PACK = {"5.1": ("PCI DSS", MVP, "Phase 2"), "5.2": ("PCI MPoC", PACKS, "Phase 5"), "5.3": ("PCI PIN", PACKS, "Phase 6"),
        "5.4": ("PCI Secure SLC", PACKS, "Phase 5"), "5.5": ("PCI Secure Software", PACKS, "Phase 5")}
PHASE68 = {"Phase 0": F, "Phase 1": F, "Phase 2": MVP, "Phase 3": COM, "Phase 4": COM, "Phase 5": PACKS,
           "Phase 6": PACKS, "Phase 7": ADV, "Phase 8": COM}

COLS = ["req_id", "description", "category", "priority", "architecture_component", "responsible_module",
        "compliance_pack", "api_or_workflow", "data_model", "security_controls", "milestone", "test_cases",
        "acceptance_criteria", "implementation_status", "external_dependencies", "human_approval",
        "classification", "source_section"]


def row_for(r):
    sec = int(r["section"])
    sub = r["subsection"]
    lead = r["lead_in"].lower()
    pack = "Common (all packs)"
    if sec == 5:
        key = sub[:3]
        if key in PACK:
            name, bucket, phase = PACK[key]
            base = ("Pack content", "Must", "Pack bundle", "compliance-packs/" + name.lower().replace("pci ", "pci-").replace(" ", "-"),
                    "Pack runtime", "Requirement, Rule Version", "FR-PACK-09", phase, "Pack regression + expert dataset",
                    "FR-PACK-01, -09; COMPLIANCE_PACK_FRAMEWORK", bucket, "Blocked (B-01) — source material and usage rights required",
                    "B-01 licence, B-02 reviewers", "Expert approval; usage rights")
            pack = name
        else:
            base = ("Pack framework", "Must", "Pack framework", "pack-registry", "—", "Pack Version",
                    "FR-PACK-09", "Phase 1", "Source-register gate", "FR-PACK-09", F, D, "B-01", "Usage rights confirmation")
    elif sec == 8:
        if "future" in lead:
            base = ("Deployment model", "Could", "Platform", "—", "Interfaces only", "—", "ADR-0020 D-8, D-10",
                    "Post-roadmap", "—", "HLD §3", FUT, "Deferred — interface preserved, not built", "—", "Product owner")
        else:
            base = ("Deployment model", "Must", "Platform", "connections, collectors", "D01, D18, D19", "Connection",
                    "ADR-0023", "Phase 1–4b", "Integration suites", "HLD §3, §10", F, D, "—", "—")
    elif sec == 68:
        phase = next((p for p in PHASE68 if sub.startswith(p)), None)
        bucket = PHASE68.get(phase, F) if phase else F
        base = ("Roadmap", "Must", "Programme", "—", "—", "—", "—", phase or "All phases", "Phase exit criteria",
                "ROADMAP, RELEASE_GATES", bucket, D, "—", "Phase approval")
    else:
        base = S[sec]
    (cat, prio, comp, mod, api, data, secc, mile, tests, acc, bucket, status, deps, appr) = base
    if sec != 5 and r["kind"] == "statement" and sec in (1, 63, 71, 72, 73, 75, 76, 77):
        status = status + "; informational/instructional statement"
    desc = (r["lead_in"] + " — " if r["lead_in"] else "") + r["text"]
    return [r["req_id"], desc, cat, prio, comp, mod, pack, api, data, secc, mile, tests, acc, status, deps, appr,
            bucket, f'§{r["section"]} {r["section_title"]}' + (f' / {sub}' if sub else "")]


def main(path):
    w = csv.writer(sys.stdout)
    w.writerow(COLS)
    for r in csv.DictReader(open(path, encoding="utf-8")):
        w.writerow(row_for(r))


if __name__ == "__main__":
    main(sys.argv[1])
