/**
 * Agent runs and the internal agent tool API (increment 1.6a; ADR-0003 rev 3, ADR-0018 revs 3-4,
 * INTERNAL_TOOL_CONTRACTS.md, LLD section 5). Core starts, resumes and cancels graph runs, mints a
 * fresh on-behalf-of token for each start and resume, and serves the Phase 1 tools on the internal
 * tool listener. Tools only read or propose: every status change goes through the transition
 * service with source {@code ai}, scope decisions through the assessment module.
 *
 * <p>Public API: the {@link com.psc.core.agentrun.AgentRuntime} port (Core to the AI service; the
 * HTTP client arrives in 1.6b). Classes under {@code internal} are private to the module.
 */
package com.psc.core.agentrun;
