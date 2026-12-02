package com.psc.core.packregistry;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Public pack-administration API for the admin listener (ADR-0034 §5). Install and withdrawal act
 * for the acting operators, each given by its namespaced identities ({@code workforce:<subject>},
 * {@code email:<verified address>}); none may be an author or approver of the pack, and each must
 * be comparable with the pack's principals (review 1.3c M5). Bundles are read only from the
 * configured artifact location and verified against the configured trusted keys.
 */
public interface PackAdministration {

  /** A refused administration call with a stable code. */
  final class Refused extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final String code;

    public Refused(String code, String message) {
      super(message);
      this.code = code;
    }

    public String code() {
      return code;
    }
  }

  /**
   * Runs every installation check without installing (request time). {@code installedBy} is the
   * attribution recorded on the version: the acting operator ids, comma-separated.
   */
  void checkInstall(
      String packId,
      String packVersion,
      String sha256,
      List<Set<String>> operators,
      String installedBy);

  /**
   * Installs after approval; checks everything again. Must run inside the approval's admin
   * transaction ({@code AdminDatabase.inTransaction}), so both commit together. Returns the pack
   * version id.
   */
  UUID install(
      String packId,
      String packVersion,
      String sha256,
      List<Set<String>> operators,
      String installedBy);

  /** True when the version exists and is under advisory (the only withdrawable state). */
  boolean withdrawable(String packId, String packVersion);

  /** Request-time separation check for a withdrawal; changes nothing. */
  void checkWithdrawal(String packId, String packVersion, List<Set<String>> operators);

  void withdraw(String packId, String packVersion, List<Set<String>> operators);

  void raiseAdvisory(
      String packId,
      String packVersion,
      String severity,
      String description,
      List<String> affectedRequirementIds,
      String operator);

  void entitle(UUID tenantId, String packId, String operator);

  void revoke(UUID tenantId, String packId, String operator);

  /** Synchronises the configured source register; returns the number of entries. */
  int syncSources(String operator);
}
