# Security review — increment 1.5a (DLP engine, seeded corpus gate, log scrubbing)

| Item | Value |
|---|---|
| Date | 2026-12-07 |
| Scope | `evidence-collection/src/psc_evidence/dlp/` (rule set, normalisation, validators, engine), `evidence-collection/tests/dlp/` (corpus and gate), `backend/.../shared/dlp/` (`DlpRuleset`, `ScrubbingEncoder`), `logback-spring.xml`, the `dlpRecogniserVersion` pin |
| Reviewer | Independent `security-reviewer` subagent (read-only), three rounds plus a final check |
| Decisions | ADR-0010 amendment 1; `EVALUATION_DLP_ENGINE.md` |

## Round 1 — 3 high, 6 medium, 2 low

| # | Finding | Resolution |
|---|---|---|
| H1 | A candidate rejected by its validator consumed the text after it, so a PAN after an unrelated number group was missed (Python and Java) | Rejected PAN, track and ISO 8583 candidates resume one character later; Java the same; corpus cases |
| H2 | Keywords joined by `_` or camelCase (`DB_PASSWORD`, `card_cvv`, `userPassword`) evaded `\b` | Keywords may sit inside an identifier; corpus cases |
| H3 | URL passwords, HTTP Basic, GitHub/GitLab/Slack/Stripe tokens, Azure account keys and headerless private-key bodies were not covered | Five rules added; corpus cases |
| M1 | URL and HTML encodings, other separators, bidi and combining characters evaded detection | Decoded scan (reject when only the decoded form shows content); wider separators; all format controls and combining marks removed. Base64/hex text recorded as residual |
| M2 | PAN inside 20+ digit runs; binary ISO 8583 dumps; EMV with padding | EMV: embedded 5A/57 search. The rest recorded as residual |
| M3 | Structured context only from the immediate key; CSV header ignored | Parent key joined; CSV header used for list-of-list rows |
| M4 | Quoted passwords only partly redacted | Quoted values captured in full |
| M5 | Memory and finding limits too loose | Offsets in an array, 5 million-character limit, findings capped across a structured document |
| M6 | Java scrubber did not normalise; other appenders could bypass it | Normalised scrub of non-ASCII lines; test that every appender uses the scrubbing encoder |
| L1 | Bounded nested patterns not analysed | Recorded as residual; adversarial timing test |
| L2 | `logback-spring.xml` replaces Spring Boot's base configuration | Documented (console only; `logging.level.*` still applies) |
| Info | A rule-file change could ship under the same version | Test records each released version with its digest |
| Gate | Only whole-value survival checked; corpus mirrored the rules | Partial-leak check (any 6 consecutive characters); review evasions added to the corpus |

## Round 2 — 1 high, 3 medium, 3 low (all fixed)

N1 quadratic retry on spaced hex (retry policy per validator, overlapping TLV windows); N2 reject false positives for key and PIN metadata (`cache_key`, `key_id`, `pin_retry_timeout_ms`) (metadata exclusions); N3 camelCase and long suffixes, headers with spaces (camelCase suffix, longer bound, keys normalised); N4 Java partial leak with two PANs side by side (redact the confirmed PAN, continue after it); N5 `+` separator, nested encodings, other line breaks; N6 Java composed combining marks (per-code-point folding); N7 hex runs over 8,192 characters (overlapping windows).

## Round 3 — 1 high, 2 medium, 2 low

| # | Finding | Resolution |
|---|---|---|
| F1 | Identifier prefix capped at 40 characters; nested keys truncated | Prefix up to 128 characters; joined keys cut at a `_` boundary within 120; long dotted and deep nested keys in the corpus |
| F2 | Exclusion words matched inside words (`account`, `terminal`, `android`) | Exclusions apply to whole identifier segments only; corpus cases |
| F3 | TLV window overlap shorter than a spaced 57 element; half-byte shift | Overlap 96 characters; shifted scan |
| F4 | Long dumps find only 5A and 57 | Recorded as residual |
| F5 | Python Unicode case folding vs Java ASCII | Patterns compiled with ASCII semantics in Python too; recorded |

## Final check

No high or critical findings and no regressions. F1–F3 closed; F4 and F5 documented. One medium item recorded as a residual: a metadata word anywhere in the identifier (including a parent key) exempts the value from the reject rules, for example `public_api.aes_key`.

## Verification

- Seeded corpus: 1,115 prohibited items across 13 categories, 0 missed (including partial survival), 0 under another category; 720 clean documents, 5 false positives (0.69%, IBAN digit groups).
- Negative checks, each run once and reverted: PAN validator disabled → gate fails; EMV rule removed → gate fails; retry-inside removed → gate fails; scrubbing encoder removed from `logback-spring.xml` → 2 Core tests fail.
- Secret scanning: test values that resemble secrets are assembled at runtime; no Gitleaks allowlist entry was added.

Residuals are listed in ADR-0010 amendment 1.
