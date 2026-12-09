package com.psc.core.shared.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares an internal pipeline operation (INTERNAL_PIPELINE_CONTRACT.md), the carve-out from
 * {@link Authz}: served only on the pipeline listener, authorized by the caller's certificate
 * identity instead of a user role, and not part of the public OpenAPI. A method carries either this
 * annotation or {@link Authz}, never both (ArchUnit and contract tests).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface PipelineAuthz {

  /** Stable action name for audit events, for example {@code pipelineScanned}. */
  String value();

  /** The identities that may call this operation. */
  PipelineIdentity[] identities();
}
