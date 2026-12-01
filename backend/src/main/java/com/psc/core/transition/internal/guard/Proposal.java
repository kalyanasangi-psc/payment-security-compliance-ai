package com.psc.core.transition.internal.guard;

import com.psc.core.transition.Dimension;
import java.util.List;
import java.util.UUID;

/**
 * A proposed status value.
 *
 * @param citations requirement ids an AI rationale cites (G6); empty for other sources
 * @param approvedByReview true only when a decided review task approves exactly this value
 */
public record Proposal(
    Dimension dimension,
    String value,
    String rationale,
    List<UUID> evidenceIds,
    Source source,
    UUID author,
    List<String> citations,
    boolean approvedByReview) {

  public Proposal {
    rationale = rationale == null ? "" : rationale;
    evidenceIds = List.copyOf(evidenceIds);
    citations = List.copyOf(citations);
  }

  public boolean is(Dimension d, String v) {
    return dimension == d && value.equals(v);
  }
}
