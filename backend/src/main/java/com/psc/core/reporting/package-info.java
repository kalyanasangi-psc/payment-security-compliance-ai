/**
 * Reports: a fixed copy of an assessment version's results with a checksum and a mandatory label
 * (FR-REP-01/02/03/04/06/07, ADR-0023 amendment 1). PDF and Excel files are written directly from
 * the copy on each download; nothing here loads anything from outside.
 *
 * <p>An AI may add a marked text about the results; Core puts the numbers in ({@link
 * com.psc.core.reporting.ReportDrafts}).
 *
 * <p>Implements {@link com.psc.core.assessment.DraftReports}. Classes under {@code internal} are
 * private to the module.
 */
package com.psc.core.reporting;
