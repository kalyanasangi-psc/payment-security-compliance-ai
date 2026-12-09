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
   * transaction ({@code AdminDatabase.inTransaction}), so both commit together. Every write needs
   * the database write grant for the pending {@code pack_install} request {@code requestId} decided
   * by {@code deciderId} (ADR-0034 amendment 2), which also closes the request as approved with
   * {@code rationale}. Returns the pack version id.
   */
  UUID install(
      String packId,
      String packVersion,
      String sha256,
      List<Set<String>> operators,
      String installedBy,
      UUID requestId,
      UUID deciderId,
      String rationale);

  /** True when the version exists and is under advisory (the only withdrawable state). */
  boolean withdrawable(String packId, String packVersion);

  /** Request-time separation check for a withdrawal; changes nothing. */
  void checkWithdrawal(String packId, String packVersion, List<Set<String>> operators);

  /**
   * Withdraws after approval, inside the approval's admin transaction, under the write grant of the
   * pending {@code pack_withdraw} request {@code requestId} decided by {@code deciderId}.
   */
  void withdraw(
      String packId,
      String packVersion,
      List<Set<String>> operators,
      UUID requestId,
      UUID deciderId,
      String rationale);

  /*
   * Single-operator step-up actions: {@code operatorId} is the acting operator (the database write
   * grant checks that they may act as pack operator); {@code operator} is their principal for the
   * audit trail.
   */

  void raiseAdvisory(
      String packId,
      String packVersion,
      String severity,
      String description,
      List<String> affectedRequirementIds,
      UUID operatorId,
      String operator);

  void entitle(UUID tenantId, String packId, UUID operatorId, String operator);

  void revoke(UUID tenantId, String packId, UUID operatorId, String operator);

  /** Synchronises the configured source register; returns the number of entries. */
  int syncSources(UUID operatorId, String operator);
}
