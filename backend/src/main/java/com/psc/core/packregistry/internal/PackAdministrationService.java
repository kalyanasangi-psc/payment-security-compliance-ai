package com.psc.core.packregistry.internal;

import com.psc.core.packregistry.PackAdministration;
import com.psc.core.packregistry.internal.persistence.AdminPackQueries;
import com.psc.core.shared.persistence.AdminDatabase;
import com.psc.pack.bundle.Ed25519;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * {@link PackAdministration} through the audited {@link PackOperator}, connected as {@code
 * psc_admin}. The trusted keys are read on every call from the configured file, so a rotation needs
 * no restart; in 1.7 the keys and the artifact location are managed by IaC.
 */
@Service
class PackAdministrationService implements PackAdministration {

  private final AdminDatabase db;
  private final String artifactDir;
  private final String trustedKeys;
  private final String sourceRegister;

  PackAdministrationService(
      AdminDatabase db,
      @Value("${psc.packs.artifact-dir:}") String artifactDir,
      @Value("${psc.packs.trusted-keys:}") String trustedKeys,
      @Value("${psc.packs.source-register:}") String sourceRegister) {
    this.db = db;
    this.artifactDir = artifactDir;
    this.trustedKeys = trustedKeys;
    this.sourceRegister = sourceRegister;
  }

  @Override
  public void checkInstall(
      String packId,
      String packVersion,
      String sha256,
      List<Set<String>> operators,
      String installedBy) {
    run(op -> op.install(packId, packVersion, sha256, operators, installedBy, true));
  }

  @Override
  public UUID install(
      String packId,
      String packVersion,
      String sha256,
      List<Set<String>> operators,
      String installedBy) {
    return joined(op -> op.install(packId, packVersion, sha256, operators, installedBy, false))
        .versionId();
  }

  @Override
  public boolean withdrawable(String packId, String packVersion) {
    return AdminPackQueries.underAdvisory(db, packId, packVersion);
  }

  @Override
  public void checkWithdrawal(String packId, String packVersion, List<Set<String>> operators) {
    run(op -> {
      op.checkWithdrawal(packId, packVersion, operators);
      return null;
    });
  }

  @Override
  public void withdraw(String packId, String packVersion, List<Set<String>> operators) {
    joined(op -> {
      op.withdraw(packId, packVersion, operators);
      return null;
    });
  }

  @Override
  public void raiseAdvisory(
      String packId,
      String packVersion,
      String severity,
      String description,
      List<String> affectedRequirementIds,
      String operator) {
    run(op -> {
      op.raiseAdvisory(
          packId, packVersion, severity, description, affectedRequirementIds, operator);
      return null;
    });
  }

  @Override
  public void entitle(UUID tenantId, String packId, String operator) {
    run(op -> {
      op.entitle(tenantId, packId, operator);
      return null;
    });
  }

  @Override
  public void revoke(UUID tenantId, String packId, String operator) {
    run(op -> {
      op.revoke(tenantId, packId, operator);
      return null;
    });
  }

  @Override
  public int syncSources(String operator) {
    Path register = required(sourceRegister, "psc.packs.source-register");
    return run(op -> op.syncSources(register, operator));
  }

  @FunctionalInterface
  private interface Work<T> {
    T apply(PackOperator operator) throws OperatorException;
  }

  /** Runs in its own transactions (request-time checks and single-operator actions). */
  private <T> T run(Work<T> work) {
    return execute(false, work);
  }

  /**
   * Runs inside the caller's admin transaction (approvals): the decision and the action commit or
   * roll back together (review 1.3c M2).
   */
  private <T> T joined(Work<T> work) {
    return execute(true, work);
  }

  private <T> T execute(boolean join, Work<T> work) {
    PackOperator operator;
    try {
      Path artifacts = required(artifactDir, "psc.packs.artifact-dir");
      var verifier =
          Ed25519.verifier(
              Ed25519.trustedKeys(
                  Files.readAllBytes(required(trustedKeys, "psc.packs.trusted-keys"))));
      operator =
          join
              ? PackOperator.joining(db.joined(), artifacts, verifier)
              : new PackOperator(db::connection, artifacts, verifier);
    } catch (IOException | GeneralSecurityException e) {
      throw new Refused("CONFIGURATION_ERROR", "pack administration is not configured");
    }
    try {
      return work.apply(operator);
    } catch (OperatorException e) {
      if (PackOperator.DATABASE_ERROR.equals(e.code())) {
        // Not a refusal: the approval rolls back and the request stays pending (N-L5).
        throw new IllegalStateException("pack administration database failure", e);
      }
      throw new Refused(e.code(), e.getMessage());
    }
  }

  private static Path required(String value, String name) {
    return Optional.ofNullable(value)
        .filter(v -> !v.isBlank())
        .map(Path::of)
        .orElseThrow(() -> new Refused("CONFIGURATION_ERROR", name + " is not configured"));
  }
}
