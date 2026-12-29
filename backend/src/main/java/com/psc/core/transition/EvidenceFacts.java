package com.psc.core.transition;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Port: evidence for a requirement, implemented by the evidence module (increment 1.5b). Facts come
 * from the answers people record (ADR-0025 amendment 2); without them the sufficiency guards G2/G3
 * fail closed.
 */
public interface EvidenceFacts {

  /**
   * What a person recorded of one piece of evidence.
   *
   * @param answers values by fact name under {@code evidence.<factKey>}
   * @param evidenceDate the day the evidence is from
   * @param receivedAt when the evidence was handed in
   */
  record Reading(
      UUID evidenceId,
      String trustLevel,
      Set<String> procedureTypes,
      LocalDate evidenceDate,
      OffsetDateTime receivedAt,
      String factKey,
      JsonNode answers) {

    public Reading {
      procedureTypes = Set.copyOf(procedureTypes);
    }
  }

  /**
   * Current evidence as whoever confirms a result sees it.
   *
   * @param acceptedOn when it was read or uploaded (UTC)
   * @param answers the answers that count, as {@code fact = value}
   * @param from the dates that the answers give for the evidence
   * @param differs whether the product itself read something else in the file
   * @param unread whether the product collected the file but could not read an answer in it
   */
  record Shown(
      String file,
      int version,
      String trustLevel,
      LocalDate acceptedOn,
      List<String> answers,
      List<LocalDate> from,
      boolean differs,
      boolean unread) {

    public Shown {
      answers = List.copyOf(answers);
      from = List.copyOf(from);
    }
  }

  /** The current evidence of a requirement with its answers. */
  List<Shown> shown(UUID versionId, String requirementId);

  /**
   * The evidence basis of a requirement.
   *
   * @param facts the {@code evidence} fact namespace for sufficiency rules
   * @param maxTrustLevel highest trust level among validated items (for example {@code
   *     T3_automated_scanner})
   * @param procedureTypes procedure types the evidence covers
   * @param declarationOnly true when only customer declarations support the requirement
   * @param aiOnly true when only AI interpretation supports the requirement (T0)
   * @param evidenceIds validated evidence items
   * @param contributors users who uploaded or collected any of the items, or recorded what one
   *     shows (SoD, G15)
   * @param readings the recorded answers that count, per piece of evidence
   */
  record EvidenceBasis(
      JsonNode facts,
      String maxTrustLevel,
      Set<String> procedureTypes,
      boolean declarationOnly,
      boolean aiOnly,
      Set<UUID> evidenceIds,
      Set<UUID> contributors,
      List<Reading> readings) {

    public EvidenceBasis {
      procedureTypes = Set.copyOf(procedureTypes);
      evidenceIds = Set.copyOf(evidenceIds);
      contributors = Set.copyOf(contributors);
      readings = List.copyOf(readings);
    }

    /** The same basis with only these answers; without any, nothing is known. */
    public EvidenceBasis withReadings(List<Reading> only) {
      return new EvidenceBasis(
          only.isEmpty() ? JsonNodeFactory.instance.objectNode() : facts,
          maxTrustLevel,
          procedureTypes,
          declarationOnly,
          aiOnly,
          evidenceIds,
          contributors,
          only);
    }

    /** A basis without recorded answers. */
    public EvidenceBasis(
        JsonNode facts,
        String maxTrustLevel,
        Set<String> procedureTypes,
        boolean declarationOnly,
        boolean aiOnly,
        Set<UUID> evidenceIds,
        Set<UUID> contributors) {
      this(
          facts,
          maxTrustLevel,
          procedureTypes,
          declarationOnly,
          aiOnly,
          evidenceIds,
          contributors,
          List.of());
    }
  }

  Optional<EvidenceBasis> basis(UUID versionId, String requirementId);
}
