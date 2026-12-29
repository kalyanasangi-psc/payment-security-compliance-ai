/**
 * Notices for people (FR-NOT-01): what waits for them, what was decided or refused, and what is
 * due. They follow from Core's domain events (ADR-0002); {@link
 * com.psc.core.notification.NoticeSource} is implemented by the module that owns a subject and
 * decides, from the current state, who is told and whether a notice still concerns them.
 *
 * <p>A notice says what kind of thing happened and for which requirement, in fixed words. It never
 * contains evidence, file names, reasons, comments or text of the AI. Emails say less still: the
 * kind, the company's name and a link to the portal. Classes under {@code internal} are private.
 */
package com.psc.core.notification;
