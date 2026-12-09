package com.psc.core.identityaccess;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The verified on-behalf-of token of the current tool call: signature, key id, type, issuer,
 * audience, lifetime, certificate binding and the {@code X-Run-Thread-Id} header were checked on
 * the internal tool listener, and the principal's membership was re-checked as active. Handlers
 * receive it as a method parameter; it never comes from the request body.
 */
public record OboCall(
    UUID tenantId,
    UUID userId,
    UUID membershipId,
    Set<UUID> productScope,
    UUID assessmentVersionId,
    UUID threadId,
    int segment,
    String graph,
    List<String> tools,
    String jti,
    Instant issuedAt,
    Instant expiresAt,
    String certificateThumbprint) {

  public OboCall {
    productScope = Set.copyOf(productScope);
    tools = List.copyOf(tools);
  }
}
