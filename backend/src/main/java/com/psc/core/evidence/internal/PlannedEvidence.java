package com.psc.core.evidence.internal;

import com.psc.core.packregistry.PackCatalogue.EvidenceDefinition;
import com.psc.core.packregistry.PackCatalogue.Procedure;
import com.psc.core.packregistry.PackCatalogue.Requirement;
import java.util.ArrayList;
import java.util.List;

/**
 * What the plan of a pack version holds, by fixed rules (FR-EVP-01, FR-COV-03).
 *
 * @param ordinal position in the order of the catalogue
 * @param definition null where the pack defines no evidence: everything about it is unknown
 */
record PlannedEvidence(Key key, int ordinal, EvidenceDefinition definition) {

  /** An entry; {@code procedureId} and {@code definitionId} are null where there is none. */
  record Key(String requirementId, String procedureId, String definitionId) {

    /** How a message names it: the smallest thing of the catalogue that is concerned. */
    String label() {
      return procedureId == null ? requirementId : procedureId;
    }
  }

  /**
   * One entry per procedure of an assessable requirement and definition that names the procedure,
   * and one without a definition for a procedure that none names. A definition that names only the
   * requirement gets an entry without a procedure. Headings have no status and so no entry.
   */
  static List<PlannedEvidence> of(
      List<Requirement> catalogue, List<EvidenceDefinition> definitions) {
    List<PlannedEvidence> plan = new ArrayList<>();
    for (Requirement requirement : catalogue) {
      if (!requirement.assessable()) {
        continue;
      }
      String id = requirement.requirementId();
      List<String> procedures =
          requirement.procedures().stream().map(Procedure::procedureId).toList();
      int before = plan.size();
      for (String procedure : procedures) {
        List<EvidenceDefinition> asking =
            definitions.stream().filter(d -> d.testingProcedureIds().contains(procedure)).toList();
        asking.forEach(d -> add(plan, id, procedure, d));
        if (asking.isEmpty()) {
          add(plan, id, procedure, null);
        }
      }
      definitions.stream()
          .filter(d -> d.requirementIds().contains(id))
          .filter(d -> d.testingProcedureIds().stream().noneMatch(procedures::contains))
          .forEach(d -> add(plan, id, null, d));
      if (plan.size() == before) {
        add(plan, id, null, null);
      }
    }
    return plan;
  }

  private static void add(
      List<PlannedEvidence> plan, String requirement, String procedure, EvidenceDefinition d) {
    plan.add(
        new PlannedEvidence(
            new Key(requirement, procedure, d == null ? null : d.definitionId()), plan.size(), d));
  }
}
