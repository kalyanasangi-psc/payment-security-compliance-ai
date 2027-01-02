package com.psc.core.transition.internal;

import com.psc.core.identityaccess.Members;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.Dimension;
import com.psc.core.transition.RulePreviews;
import com.psc.core.transition.VersionLookup.VersionContext;
import com.psc.core.transition.internal.persistence.StatusStore;
import com.psc.core.transition.internal.persistence.StatusStore.ProposalRow;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** One requirement with everything a person needs to assess it ({@code RequirementDetail}). */
@Service
class RequirementDetails {

  /** Shown entries of each list; older ones stay in the export of the version. */
  private static final int LATEST = 50;

  /** As for the evidence itself. */
  private static final Set<Role> SEE_EVIDENCE =
      Set.of(
          Role.COMPLIANCE_MANAGER,
          Role.SECURITY_MANAGER,
          Role.PRODUCT_OWNER,
          Role.INTERNAL_ASSESSOR,
          Role.EXTERNAL_ASSESSOR);

  /** Who sees who proposed something (M2 decision 3): the roles that decide reviews. */
  private static final Set<Role> SEE_PEOPLE =
      Set.of(
          Role.ORG_ADMIN,
          Role.COMPLIANCE_MANAGER,
          Role.SECURITY_MANAGER,
          Role.PRODUCT_OWNER,
          Role.INTERNAL_ASSESSOR,
          Role.EXTERNAL_ASSESSOR);

  record ProposalView(
      UUID proposalId,
      String dimension,
      String proposedValue,
      String resultingValue,
      String verdict,
      String rationale,
      String source,
      String author,
      boolean byMe,
      UUID reviewId,
      OffsetDateTime createdAt) {}

  record ChangeView(
      String dimension,
      String from,
      String to,
      String source,
      JsonNode reasons,
      OffsetDateTime createdAt) {}

  record View(
      Map<String, Object> status,
      String title,
      String text,
      List<PackCatalogue.Procedure> procedures,
      List<RulePreviews.Preview> rules,
      List<ProposalView> proposals,
      List<ChangeView> changes) {

    View {
      status = java.util.Collections.unmodifiableMap(status);
      procedures = List.copyOf(procedures);
      rules = rules == null ? null : List.copyOf(rules);
      proposals = List.copyOf(proposals);
      changes = List.copyOf(changes);
    }
  }

  private final StatusStore store;
  private final PackCatalogue catalogue;
  private final Members members;
  private final RulePreviews rules;
  private final JsonMapper json;

  RequirementDetails(
      StatusStore store,
      PackCatalogue catalogue,
      Members members,
      RulePreviews rules,
      JsonMapper json) {
    this.store = store;
    this.catalogue = catalogue;
    this.members = members;
    this.rules = rules;
    this.json = json;
  }

  /**
   * What the rules say now, or null where that would mislead or cannot be asked: a closed version
   * was decided on what held then, and a withdrawn standard is not evaluated any more. Only for
   * those who may read the evidence the rules look at.
   */
  private List<RulePreviews.Preview> today(
      VersionContext version, String requirementId, TenantContext me) {
    PackCatalogue.PackVersion pack = catalogue.version(version.packVersionId()).orElseThrow();
    return version.immutable()
            || "withdrawn".equals(pack.state())
            || !catalogue.entitled(pack.packId())
            || !me.hasAnyRole(SEE_EVIDENCE)
        ? null
        : rules.preview(version, requirementId, Set.of());
  }

  /** The caller checked that the version is visible. */
  @Transactional(propagation = Propagation.MANDATORY)
  View view(VersionContext version, String requirementId) {
    StatusStore.StatusRow row =
        store.find(version.versionId(), requirementId).orElseThrow(ApiException::notFound);
    PackCatalogue.Requirement requirement =
        catalogue
            .requirement(version.packVersionId(), requirementId)
            .orElseThrow(ApiException::notFound);
    TenantContext me = TenantContextHolder.require();
    List<ProposalRow> proposals = store.proposals(version.versionId(), requirementId, LATEST);
    Map<UUID, String> authors =
        me.hasAnyRole(SEE_PEOPLE)
            ? members.emails(
                proposals.stream()
                    .map(ProposalRow::author)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet()))
            : Map.of();
    UUID myself = me.userId().orElse(null);
    return new View(
        TransitionController.view(row, version.versionNo()),
        requirement.shortTitle(),
        catalogue.permittedText(version.packVersionId(), requirementId).orElse(null),
        requirement.procedures(),
        today(version, requirementId, me),
        proposals.stream()
            .map(p ->
                new ProposalView(
                    p.id(),
                    apiName(p.dimension()),
                    p.proposedValue(),
                    p.resultingValue(),
                    p.verdict(),
                    p.rationale(),
                    p.source(),
                    p.author() == null ? null : authors.get(p.author()),
                    p.author() != null && p.author().equals(myself),
                    p.reviewId(),
                    p.createdAt()))
            .toList(),
        store.changes(version.versionId(), requirementId, LATEST).stream()
            .map(c ->
                new ChangeView(
                    apiName(c.dimension()),
                    c.from(),
                    c.to(),
                    c.source(),
                    json.readTree(c.reasonsJson()),
                    c.createdAt()))
            .toList());
  }

  private static String apiName(String column) {
    // An acceptance is in the history too, but it is no dimension that can be proposed.
    if ("human_acceptance".equals(column)) {
      return "humanAcceptance";
    }
    return Arrays.stream(Dimension.values())
        .filter(d -> d.column().equals(column))
        .map(Dimension::apiName)
        .findFirst()
        .orElseThrow();
  }
}
