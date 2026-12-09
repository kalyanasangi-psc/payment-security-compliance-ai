package com.psc.core.identityaccess;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Mints on-behalf-of tokens for graph runs (ADR-0018 revs 3-4, ADR-0028 §3): bound to tenant,
 * initiating principal and membership, product scope, assessment version, thread, graph, allowed
 * tools and the AI service certificate ({@code cnf.x5t#S256}); lifetime at most 15 minutes. Only
 * the agent-run module mints (ArchUnit).
 */
public interface OboIssuer {

  /** Token lifetime (ADR-0018 rev 3). */
  java.time.Duration LIFETIME = java.time.Duration.ofMinutes(15);

  /**
   * What a token grants.
   *
   * @param productScope ABAC products the run may touch (the assessment's product)
   * @param tools tool names; core-only tools are refused by the issuer
   * @param segment the run segment the token is for; a resume starts a new segment, so tokens of an
   *     earlier segment stop working (security review 1.6a L2)
   * @param certificateThumbprint base64url SHA-256 of the AI service certificate (RFC 8705)
   * @param notAfter the token never outlives this instant (the run segment's end)
   */
  record Grant(
      UUID tenantId,
      UUID userId,
      UUID membershipId,
      Set<UUID> productScope,
      UUID assessmentVersionId,
      UUID threadId,
      int segment,
      String graph,
      List<String> tools,
      String certificateThumbprint,
      Instant notAfter) {

    public Grant {
      productScope = Set.copyOf(productScope);
      tools = List.copyOf(tools);
    }
  }

  /** Mints a token, or throws {@link IllegalArgumentException} for an invalid grant. */
  OboToken mint(Grant grant);
}
