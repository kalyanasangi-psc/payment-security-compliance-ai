package com.psc.core.packregistry.internal;

import com.psc.core.packregistry.PackAdministration;
import com.psc.core.packregistry.internal.persistence.AdminPackQueries;
import com.psc.core.shared.persistence.AdminDatabase;
import com.psc.pack.bundle.PackSignatures;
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
 * psc_admin}: every write goes through the gated database functions under a write grant for the
 * approved request or the acting operator (ADR-0034 amendment 2). The trusted keys are read on
 * every call from the configured file, so a rotation needs no restart; in 1.7 the keys and the
 * artifact location are managed by IaC.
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
    run(
        PackOperator.Gate.NONE,
        op -> op.install(packId, packVersion, sha256, operators, installedBy, true));
  }

  @Override
  public UUID install(
      String packId,
      String packVersion,
      String sha256,
      List<Set<String>> operators,
      String installedBy,
      UUID requestId,
      UUID deciderId,
      String rationale) {
    return joined(
            store -> store.beginWrite(requestId, "pack_install", deciderId, rationale),
            op -> op.install(packId, packVersion, sha256, operators, installedBy, false))
        .versionId();
  }

  @Override
  public boolean withdrawable(String packId, String packVersion) {
    return AdminPackQueries.underAdvisory(db, packId, packVersion);
  }

  @Override
  public void checkWithdrawal(String packId, String packVersion, List<Set<String>> operators) {
    run(
        PackOperator.Gate.NONE,
        op -> {
          op.checkWithdrawal(packId, packVersion, operators);
          return null;
        });
  }

  @Override
  public void withdraw(
      String packId,
      String packVersion,
      List<Set<String>> operators,
      UUID requestId,
      UUID deciderId,
      String rationale) {
    joined(
        store -> store.beginWrite(requestId, "pack_withdraw", deciderId, rationale),
        op -> {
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
      UUID operatorId,
      String operator) {
    action(
        store -> store.beginAction(operatorId, "raiseAdvisory", packId, packVersion),
        op -> {
          op.raiseAdvisory(
              packId, packVersion, severity, description, affectedRequirementIds, operator);
          return null;
        });
  }

  @Override
  public void entitle(UUID tenantId, String packId, UUID operatorId, String operator) {
    action(
        store -> store.beginAction(operatorId, "entitlePack", packId, null),
        op -> {
          op.entitle(tenantId, packId, operator);
          return null;
        });
  }

  @Override
  public void revoke(UUID tenantId, String packId, UUID operatorId, String operator) {
    action(
        store -> store.beginAction(operatorId, "revokePackEntitlement", packId, null),
        op -> {
          op.revoke(tenantId, packId, operator);
          return null;
        });
  }

  @Override
  public int syncSources(UUID operatorId, String operator) {
    Path register = required(sourceRegister, "psc.packs.source-register");
    return action(
        store -> store.beginAction(operatorId, "syncSourceRegister", null, null),
        op -> op.syncSources(register, operator));
  }

  @FunctionalInterface
  private interface Work<T> {
    T apply(PackOperator operator) throws OperatorException;
  }

  /** Runs in its own transactions (request-time checks and single-operator actions). */
  private <T> T run(PackOperator.Gate gate, Work<T> work) {
    return execute(false, gate, work);
  }

  /**
   * A single-operator action: joins the admin transaction open on this thread (the admin
   * Idempotency-Key handling, so the action and its stored response commit together; gate 21 fix
   * b), else runs in its own transactions. One pack write grant exists per transaction ({@code
   * pack_write_grant} is unique per xact), so a request may join at most one such action (review
   * I2).
   */
  private <T> T action(PackOperator.Gate gate, Work<T> work) {
    return execute(db.transactionOpen(), gate, work);
  }

  /**
   * Runs inside the caller's admin transaction (approvals): the decision and the action commit or
   * roll back together (review 1.3c M2).
   */
  private <T> T joined(PackOperator.Gate gate, Work<T> work) {
    return execute(true, gate, work);
  }

  private <T> T execute(boolean join, PackOperator.Gate gate, Work<T> work) {
    PackOperator operator;
    try {
      Path artifacts = required(artifactDir, "psc.packs.artifact-dir");
      var verifier =
          PackSignatures.verifier(
              PackSignatures.trustedKeys(
                  Files.readAllBytes(required(trustedKeys, "psc.packs.trusted-keys"))));
      operator =
          join
              ? PackOperator.joining(db.joined(), gate, artifacts, verifier)
              : PackOperator.gated(db::connection, gate, artifacts, verifier);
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
