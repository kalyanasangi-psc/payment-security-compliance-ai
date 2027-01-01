package com.psc.core.architecture.internal;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.psc.core.architecture.ArchitectureProposals;
import com.psc.core.architecture.internal.Model.DataFlow;
import com.psc.core.architecture.internal.Model.Element;
import com.psc.core.architecture.internal.Model.Fact;
import com.psc.core.architecture.internal.Model.Part;
import com.psc.core.architecture.internal.Model.Relationship;
import com.psc.core.architecture.internal.Model.TrustBoundary;
import com.psc.core.architecture.internal.persistence.ArchitectureStore;
import com.psc.core.architecture.internal.persistence.ArchitectureStore.VersionRow;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.tenancy.ProductDirectory;
import com.psc.core.transition.Guardrails;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** Versions of the model of an environment (FR-ARCH-01 to 03, 05, 06). */
@Service
class ArchitectureService {

  /** More than people save by hand; keeps one environment from filling the database. */
  static final int MAX_VERSIONS_A_DAY = 100;

  /** What a person decided about a version. */
  record DecisionView(String decision, String corrections, String decidedAt) {}

  /** A version in the list. */
  record Summary(
      String architectureVersionId,
      int versionNo,
      String createdAt,
      boolean confirmed,
      boolean proposedByAi,
      ProposalView proposal,
      DecisionView decision,
      String etag) {}

  /** The run that proposed a version, and the assessment in which it read its sources. */
  record ProposalView(String agentRunId, String assessmentId) {}

  /** Who confirmed a version. */
  record Confirmation(String confirmedBy, String confirmedAt) {}

  /** One version as in {@code customer-architecture.schema.json}. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record View(
      String schemaVersion,
      String architectureVersionId,
      String environmentId,
      int versionNo,
      String previousVersionId,
      String createdAt,
      Confirmation confirmation,
      List<Element> elements,
      List<Relationship> relationships,
      List<DataFlow> dataFlows,
      List<TrustBoundary> trustBoundaries) {}

  private final ArchitectureStore store;
  private final ProductDirectory products;
  private final Guardrails guardrails;
  private final AuditLog audit;

  ArchitectureService(
      ArchitectureStore store, ProductDirectory products, Guardrails guardrails, AuditLog audit) {
    this.store = store;
    this.products = products;
    this.guardrails = guardrails;
    this.audit = audit;
  }

  List<Summary> list(UUID environmentId) {
    requireEnvironment(environmentId);
    return store.versions(environmentId).stream().map(ArchitectureService::summary).toList();
  }

  View get(UUID id) {
    VersionRow version = visible(id);
    return view(version, store.model(id));
  }

  /**
   * Saves a whole model as the next version. {@code basedOn} is the version the person started
   * from, null for the first one: whoever works on an older one would undo the changes of others.
   */
  Summary create(UUID environmentId, UUID basedOn, Model wanted) {
    requireEnvironment(environmentId);
    ModelChecks.require(wanted);
    requireTexts(wanted);
    List<VersionRow> versions = store.versions(environmentId);
    VersionRow latest = versions.isEmpty() ? null : versions.getFirst();
    UUID latestId = latest == null ? null : latest.id();
    if (!java.util.Objects.equals(latestId, basedOn)) {
      throw ArchitectureStore.outdated();
    }
    if (latest != null && store.savedToday(environmentId) >= MAX_VERSIONS_A_DAY) {
      throw ApiException.conflict(
          "TOO_MANY_VERSIONS",
          "At most " + MAX_VERSIONS_A_DAY + " versions can be saved in 24 hours; go on later");
    }
    // What a person records after rejecting it from the AI is their own word, not the AI's.
    Model before = modelOf(standing(versions));
    if (ModelDiff.of(before, wanted).changes().isEmpty()) {
      throw ApiException.conflict("ARCHITECTURE_UNCHANGED", "Nothing was changed");
    }
    Model model = sourced(wanted, before);
    UUID id = UUID.randomUUID();
    int versionNo = latest == null ? 1 : latest.versionNo() + 1;
    store.insert(id, environmentId, versionNo, latestId, null, model);
    audit.record(
        "createArchitectureVersion",
        AuditOutcome.SUCCESS,
        "architecture_version",
        id.toString(),
        Map.of("environmentId", environmentId.toString(), "versionNo", String.valueOf(versionNo)));
    return summary(store.version(id).orElseThrow());
  }

  /**
   * Adds what the AI read to the newest version people stand behind, as a version that counts for
   * nothing until a person confirms it. It changes and removes nothing.
   *
   * @return null when there is nothing new, or when a person has to decide first
   */
  UUID propose(UUID runId, ArchitectureProposals.Proposal proposal) {
    UUID environmentId = store.environmentOfRun(runId);
    List<VersionRow> versions = store.versions(environmentId);
    VersionRow latest = versions.isEmpty() ? null : versions.getFirst();
    if (latest != null
        && (latest.decision() == null || store.savedToday(environmentId) >= MAX_VERSIONS_A_DAY)) {
      return null;
    }
    // What the AI proposed once and a person rejected or took out is not proposed again.
    List<Model> proposedBefore =
        versions.stream().filter(v -> v.runId() != null).map(v -> store.model(v.id())).toList();
    VersionRow base = standing(versions);
    if (base != null && !"confirm".equals(base.decision())) {
      return null;
    }
    Model before = modelOf(base);
    Model model =
        ModelAdditions.to(
            before, proposal, proposedBefore, runId, text -> guardrails.freeText(text).isEmpty());
    if (ModelDiff.of(before, model).changes().isEmpty()) {
      return null;
    }
    ModelChecks.require(model);
    requireTexts(model);
    UUID id = UUID.randomUUID();
    int versionNo = latest == null ? 1 : latest.versionNo() + 1;
    store.insert(id, environmentId, versionNo, latest == null ? null : latest.id(), runId, model);
    audit.record(
        "proposeArchitectureVersion",
        AuditOutcome.SUCCESS,
        "architecture_version",
        id.toString(),
        Map.of(
            "environmentId", environmentId.toString(),
            "versionNo", String.valueOf(versionNo),
            "agentRunId", runId.toString()));
    return id;
  }

  /** The newest version that is not a rejected proposal of the AI; null if there is none. */
  private static VersionRow standing(List<VersionRow> newestFirst) {
    return newestFirst.stream()
        .filter(v -> v.runId() == null || !"reject".equals(v.decision()))
        .findFirst()
        .orElse(null);
  }

  private Model modelOf(VersionRow version) {
    return version == null
        ? new Model(List.of(), List.of(), List.of(), List.of())
        : store.model(version.id());
  }

  /** Confirms or rejects the latest version; what was decided stays. */
  Map<String, String> decide(UUID id, String decision, String corrections, String ifMatch) {
    VersionRow version = visible(id);
    boolean reject = "reject".equals(decision);
    if (reject == (corrections == null)) {
      throw ApiException.badRequest(
          "INVALID_REQUEST",
          reject ? "Say what has to be corrected" : "A confirmation has no corrections");
    }
    if (corrections != null) {
      refuse(guardrails.freeText(corrections));
    }
    if (version.decision() != null) {
      throw ApiException.conflict(
          "ARCHITECTURE_DECIDED", "This version has been confirmed or rejected already");
    }
    if (!store.latest(version.environmentId()).orElseThrow().id().equals(id)) {
      throw ArchitectureStore.outdated();
    }
    if (!etag(version).equals(ifMatch)) {
      throw new ApiException(
          HttpStatus.PRECONDITION_FAILED,
          "PRECONDITION_FAILED",
          "This is not the version that was shown");
    }
    String at = store.decide(id, decision, corrections).toInstant().toString();
    audit.record(
        "confirmProfile",
        AuditOutcome.SUCCESS,
        "architecture_version",
        id.toString(),
        Map.of("decision", decision, "versionNo", String.valueOf(version.versionNo())));
    return Map.of("recordedAt", at);
  }

  /** What a decision names as seen: which version, and whether it was decided. */
  private static String etag(VersionRow version) {
    return "\"av-" + version.versionNo() + (version.decision() == null ? "-open\"" : "-decided\"");
  }

  /** What changed from {@code against} to {@code id}; both belong to the same environment. */
  ModelDiff diff(UUID id, UUID against) {
    VersionRow version = visible(id);
    VersionRow other = visible(against);
    if (!version.environmentId().equals(other.environmentId())) {
      throw ApiException.notFound();
    }
    return ModelDiff.of(store.model(against), store.model(id));
  }

  /** A part that stayed the same keeps its source; for the rest it is who saves it now. */
  private static Model sourced(Model wanted, Model before) {
    List<Fact> mine = Fact.declared(me().toString());
    return new Model(
        wanted.elements().stream()
            .map(e ->
                new Element(
                    e.elementId(),
                    e.type(),
                    e.name(),
                    e.componentVersion(),
                    facts(e, before.elements(), Element::facts, mine)))
            .toList(),
        wanted.relationships().stream()
            .map(r ->
                new Relationship(
                    r.relationshipId(),
                    r.from(),
                    r.to(),
                    r.type(),
                    facts(r, before.relationships(), Relationship::facts, mine)))
            .toList(),
        wanted.dataFlows().stream()
            .map(f ->
                new DataFlow(
                    f.flowId(),
                    f.kind(),
                    f.dataTypes(),
                    f.path(),
                    facts(f, before.dataFlows(), DataFlow::facts, mine)))
            .toList(),
        wanted.trustBoundaries().stream()
            .map(b ->
                new TrustBoundary(
                    b.boundaryId(),
                    b.name(),
                    b.members(),
                    facts(b, before.trustBoundaries(), TrustBoundary::facts, mine)))
            .toList());
  }

  private static <T extends Part> List<Fact> facts(
      T part, List<T> before, java.util.function.Function<T, List<Fact>> of, List<Fact> mine) {
    return before.stream()
        .filter(b -> b.id().equals(part.id()) && b.content().equals(part.content()))
        .findFirst()
        .map(of)
        .orElse(mine);
  }

  private void requireTexts(Model model) {
    List<List<String>> lists = ModelChecks.texts(model);
    List<Map<String, String>> violations = new ArrayList<>();
    lists.stream()
        .flatMap(List::stream)
        .distinct()
        .forEach(text -> violations.addAll(guardrails.freeText(text)));
    if (violations.isEmpty()) {
      lists.stream().distinct().forEach(list -> violations.addAll(guardrails.entries(list)));
    }
    refuse(violations.stream().distinct().toList());
  }

  private static void refuse(List<Map<String, String>> violations) {
    if (!violations.isEmpty()) {
      throw ApiException.rejected("Rejected by compliance guardrails", violations);
    }
  }

  /** Also for a repeated request, whose stored answer would skip the checks inside. */
  VersionRow visible(UUID id) {
    VersionRow version = store.version(id).orElseThrow(ApiException::notFound);
    requireEnvironment(version.environmentId());
    return version;
  }

  void requireEnvironment(UUID environmentId) {
    products
        .productOfEnvironment(environmentId)
        .filter(TenantContextHolder.require()::canAccessProduct)
        .orElseThrow(ApiException::notFound);
  }

  private static Summary summary(VersionRow v) {
    return new Summary(
        v.id().toString(),
        v.versionNo(),
        v.createdAt().toInstant().toString(),
        "confirm".equals(v.decision()),
        v.runId() != null,
        v.runId() == null
            ? null
            : new ProposalView(v.runId().toString(), v.assessmentId().toString()),
        v.decision() == null
            ? null
            : new DecisionView(v.decision(), v.corrections(), v.decidedAt().toInstant().toString()),
        etag(v));
  }

  private static View view(VersionRow v, Model model) {
    return new View(
        "1.0",
        v.id().toString(),
        v.environmentId().toString(),
        v.versionNo(),
        v.previousId() == null ? null : v.previousId().toString(),
        v.createdAt().toInstant().toString(),
        "confirm".equals(v.decision())
            ? new Confirmation(v.decidedBy().toString(), v.decidedAt().toInstant().toString())
            : null,
        model.elements(),
        model.relationships(),
        model.dataFlows(),
        model.trustBoundaries());
  }

  private static UUID me() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }
}
