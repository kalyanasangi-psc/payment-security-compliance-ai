# ADR-0029 — AI output sinks and safe rendering

| Status | **Approved** 2026-11-30 at Checkpoint B (D-03, `planning/APPROVAL_DECISIONS.md`); originally Proposed · 2026-11-30 (resolves SR-08; supports SR-10) |
|---|---|
| Sources | P09-S51 (output guardrails, safe report rendering), P09-S49, SECURITY_REVIEW |

1. **Typed sinks only.** Model-generated text reaches users only through Core tools: `post_assistant_message`, `ask_clarification`, `submit_report_narrative`, plus rationale fields of `propose_*` tools. Core applies, before storing or streaming: DLP, restricted vocabulary (G13), URL and markup sanitisation, and length limits.
2. **Streaming after checks.** Core streams assistant output to the browser in **segments** (sentence or ≤ 400 characters) after DLP and G13 run on a sliding buffer with overlap, so patterns cannot straddle chunk boundaries.
3. **Rendering.** AI- and evidence-derived text is rendered as plain text or allowlisted markdown: no images, no raw HTML, links shown as text with the full URL and never auto-fetched. Mermaid renders with `securityLevel: 'strict'` and labels escaped. CSP: `default-src 'self'; img-src 'self' data:; connect-src 'self'; script-src 'self'; object-src 'none'; frame-ancestors 'none'; require-trusted-types-for 'script'`.
4. **Documents.** DOCX/PDF exports contain no external references (INCLUDEPICTURE, remote templates, external hyperlinks rendered as text); CSV/XLSX formulas neutralised.
5. **Tests.** The injection suite (gate #15) includes exfiltration-by-rendering cases (markdown images, links, DOCX fields, Mermaid labels).

**Requirement impact.** FR-GRD-07, FR-REP-07.
