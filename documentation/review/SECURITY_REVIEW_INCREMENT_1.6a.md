# Security review — increment 1.6a (Core internal tool API)

| Item | Value |
|---|---|
| Date | 2026-12-09 |
| Scope | Tool listener and `MutualTls`; OBO tokens (`identityaccess/internal/obo`); agent runs (`agentrun`, Flyway V13); Phase 1 tools; AI proposal paths in transition, assessment (scope), review and rules runtime; gate #16 suite |
| Reviewer | Independent `security-reviewer` subagent (read-only): review, re-review, final check |
| Decisions | ADR-0018 amendment 1 |

## Review — 0 critical, 1 high, 4 medium, 5 low

Holding from the start: token format and validation (exact member sets, EdDSA only, no duplicate keys, bounded size, signature over received bytes, lifetime and skew), certificate and thread binding, tenant from the token only, membership and product re-checks, tool and graph scopes, `refresh_obo` never widening.

| # | Finding | Resolution |
|---|---|---|
| H1 | An AI scope proposal could supersede a person's decision, even an accepted one, and cancel its review | Refused with 409 when the live decision is human-owned or accepted (locking read); gate case |
| M1 | AI escalations could cancel live review tasks | AI review requests reuse the live task and never cancel |
| M2 | The AI runtime was called inside the database transaction | Called after commit; failures recorded separately (failed start/resume marks the run failed; failed cancel audited, cancellation stands) |
| M3 | `validate_compliance_rule` wrote rows while classed as a read | Evaluates without recording |
| M4 | Gate #16 counted rows only and missed cases | Row hashes of 16 business tables and the run for both tenants; 13 cases added |
| L1–L5 | Role downgrade not re-checked; pre-resume tokens; unaudited internal errors; replay after quota; scope citations dropped | Role re-check; `seg` claim; internal errors audited; replay before quota and re-run reads counted; citations stored |
| Check | Could an AI conclusion count without human review? | Yes (completion did not require per-requirement acceptance): new guard **G16** escalates every AI-sourced satisfied, not satisfied or not applicable to an assessor; an approval applies the escalated value |

## Re-review — nothing blocking; 1 medium, 3 low (all fixed)

M1 was still open on the transition path, which G16 now routes every AI conclusion through: AI status proposals are refused (`STATUS_HUMAN_OWNED`) while a review task is live, after a human acceptance, when a person or review set the value, or when they would reopen Satisfied; gate cases added. Lows: every runtime failure surfaces as `AgentRuntimeUnavailable` (contract test); replays of a failed start or resume answer from the run's current state (503); the segment is re-checked after the run lock.

## Verification

- Gate #16: 65 cases, all refused as expected, audited and leaving both tenants' state unchanged.
- Negative checks (reverted): tool-in-token check removed → `tool-not-in-token` returned 200 and changed state, suite fails; certificate-binding check removed → `certificate-not-bound` returned 200, suite fails.
- One existing test changed on purpose: the G6 case for an AI Satisfied with resolvable citations now expects escalation (G16) instead of acceptance.
