/**
 * Review queue (FR-REV-01/03, ADR-0025 amendment 1): tasks raised by guarded transitions, lifecycle
 * interrupts, scope exclusions, pack advisories and migrations; assignment, expiry back to the
 * queue, overdue flags, and decisions with step-up, If-Match and segregation of duties.
 *
 * <p>Public API: {@link com.psc.core.review.ReviewTasks} to raise and query tasks, and {@link
 * com.psc.core.review.ReviewOutcomes}, which the module owning a task's subject implements to apply
 * a decision. Classes under {@code internal} are private.
 */
package com.psc.core.review;
