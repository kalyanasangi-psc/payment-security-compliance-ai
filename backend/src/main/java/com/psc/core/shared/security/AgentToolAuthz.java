package com.psc.core.shared.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares the internal agent tool operation (INTERNAL_TOOL_CONTRACTS.md, increment 1.6a), the
 * second carve-out from {@link Authz}: served only on the internal tool listener, authorized by the
 * AI service certificate and a verified on-behalf-of token (tenant, scope, run and allowed tools
 * come only from the token), and not part of the public OpenAPI. A method carries exactly one of
 * {@link Authz}, {@link PipelineAuthz} or this annotation (ArchUnit and contract tests).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface AgentToolAuthz {

  /** Stable action name for audit events. */
  String value();
}
