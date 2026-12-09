# Evaluation record — DLP engine for Phase 1

| Item | Value |
|---|---|
| Date | 2026-12-07 |
| Decision | Own recogniser set and engine (Python standard library). Presidio not adopted for Phase 1 |
| Decided by | Product owner, 2026-12-07 (increment 1.5a planning) |
| Required by | CLAUDE.md §3 (evaluate Presidio before adopting it); ADR-0010 ("adoption requires an evaluation record") |
| Scope | The DLP engine only. Docling (parsing) and ClamAV (malware scanning) remain unevaluated and are part of increment 1.5c |

## 1. What the engine must detect (ADR-0010, FR-ING-04)

Full PAN (with allowed truncation formats once B-01 is resolved), track data, CVV/CVC in context, PINs and PIN blocks, private keys and clear secret keys, cloud credentials, JWT and OAuth tokens, generic high-entropy secrets, passwords in configuration, ISO 8583 messages and EMV TLV data. It must run before persistence, indexing and LLM transmission, be versioned, and record its version in provenance.

## 2. Options compared

| Criterion | Microsoft Presidio (proposed in ADR-0010) | Own engine (chosen) |
|---|---|---|
| Coverage of payment-specific types | Built-in credit-card recogniser (pattern plus checksum). Track data, PIN blocks, ISO 8583, EMV TLV, symmetric key values and the payment-specific context rules would all be custom recognisers | All ADR-0010 categories implemented as one declarative rule file (`psc_evidence/dlp/rules/dlp-rules.json`) with structural validators (Luhn and issuer range, track layout, ISO 8583 bitmap and field 2, BER-TLV with sensitive tags, JWT header, entropy) |
| Runtime dependencies | Presidio packages plus an NLP engine (spaCy model by default) and their transitive dependencies, all needing licence and SBOM review | None beyond the Python standard library |
| Shared definition with Core log scrubbing (ADR-0013) | Patterns live in Python recogniser classes; a Java subset would have to be derived separately | The same JSON file is packaged into Core; rules marked `logScrub` are applied by `ScrubbingEncoder` |
| Determinism and versioning | Recogniser behaviour depends on library and model versions | Version and canonical digest of one file; pinned on assessments (`dlpRecogniserVersion`) |
| Named-entity detection (names, addresses) | Strength of Presidio | Not covered. Not a Phase 1 requirement (FR-ING-04 lists payment data and secrets only) |
| CVE history | Not assessed: Presidio was not adopted, so no dependency review was run | No third-party code; review surface is our own code (independent security review of 1.5a) |
| Latency | Not measured | About 1.5–1.9 million characters per second on a developer laptop for the corpus documents and a 1.9 million-character document (2026-12-07, an earlier draft of rule set 1.0.0, single thread, while other builds ran; not re-measured after the review changes). Recorded for information; NFR-PERF-08 applies to the whole pipeline and is measured in 1.5c |

## 3. Measured results of the chosen engine

The seeded corpus is generated at test time from a fixed seed (`evidence-collection/tests/dlp/corpus.py`); nothing secret-looking is committed.

| Measure | Result (rule set 1.0.0) | Gate |
|---|---|---|
| Seeded prohibited items | 1,115 across all 13 categories, in text, log, CSV, JSON, XML, YAML, INI, HTTP, URL and email carriers, with evasions (separators, neighbouring numbers, fullwidth and Arabic-Indic digits, zero-width and bidi characters, line breaks, single and double URL and HTML encoding, `+` and line-separator splits, two PANs side by side, identifier-style and camelCase keys, nested and CSV-header context, vendor token formats, long and half-byte-shifted hex dumps, long dotted and deeply nested keys) | — |
| Missed (value survives in whole or in part, or result `clean`) | 0 | 0 (FR-ING-04: 100%) |
| Caught under another category | 0 | 0 |
| Clean documents | 720, including identifiers that name key and PIN metadata (`cache_key`, `key_id`, `pin_retry_timeout_ms`) | — |
| False-positive documents | 5 (0.69%), all IBAN digit groups that pass the Luhn check | ≤ 1% |

The report is written to `evidence-collection/build/dlp-corpus-report.json` on every test run.

## 4. Revisit

Presidio (or another engine) should be reconsidered when personal data beyond payment data and secrets comes into scope, for example names and addresses in evidence or chat. A replacement must pass the same corpus gate.
