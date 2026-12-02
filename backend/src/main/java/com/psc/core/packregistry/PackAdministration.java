package com.psc.core.packregistry;

import java.util.List;
import java.util.UUID;

/**
 * Public pack-administration API for the admin listener (ADR-0034 §5). Every call acts for the
 * given operator identities (lower-cased email and IdP subject of each acting operator); none may
 * be an author or approver of the pack. Bundles are read only from the configured artifact location
 * and verified against the configured trusted keys.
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
      String packId, String packVersion, String sha256, List<String> operators, String installedBy);

  /**
   * Installs after approval; checks everything again. Must run inside the approval's admin
   * transaction ({@code AdminDatabase.inTransaction}), so both commit together. Returns the pack
   * version id.
   */
  UUID install(
      String packId, String packVersion, String sha256, List<String> operators, String installedBy);

  /** True when the version exists and is under advisory (the only withdrawable state). */
  boolean withdrawable(String packId, String packVersion);

  void withdraw(String packId, String packVersion, List<String> operators);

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
