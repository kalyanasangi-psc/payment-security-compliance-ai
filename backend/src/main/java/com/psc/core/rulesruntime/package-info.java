/**
 * Rules runtime in Core (ADR-0007, amendment 1): evaluates installed rule versions with a pinned
 * rules-runtime version and records every evaluation (FR-RULE-05). Rules see facts only; results
 * are proposals for the transition service (increment 1.3), never status writes.
 */
package com.psc.core.rulesruntime;
