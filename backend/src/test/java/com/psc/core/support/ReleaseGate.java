package com.psc.core.support;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a test class or method as evidence for release gates (RELEASE_GATES.md §1). The {@link
 * GateReportListener} writes {@code build/gate-reports/gate-<n>.json} for each gate that ran.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface ReleaseGate {
  /** The gate numbers this test is evidence for. */
  int[] value();
}
