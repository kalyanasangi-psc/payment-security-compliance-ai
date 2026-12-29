/**
 * What a company uses, and its limits (FR-COM-01, FR-TEN-04, ADR-0026 amendment 1). The module that
 * owns something limited says how much of it is in use ({@link com.psc.core.commercial.Metered})
 * and asks for room before it creates more ({@link com.psc.core.commercial.Quotas}). A limit stops
 * new work only: nothing that exists is changed or hidden by it. Classes under {@code internal} are
 * private.
 */
package com.psc.core.commercial;
