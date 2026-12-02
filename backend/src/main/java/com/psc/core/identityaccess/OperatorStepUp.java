package com.psc.core.identityaccess;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Public identity API for the admin side (ADR-0034 §4): verifies the signed-in operator's step-up
 * assertion for an admin action and resets another operator's passkeys after an approved request.
 */
public interface OperatorStepUp {

  /**
   * Verifies the {@code X-Step-Up-Assertion} of the current operator for this action, resource and
   * request body, or throws 403 STEP_UP_REQUIRED / STEP_UP_INVALID. Returns the step-up evidence
   * for the audit details.
   */
  Map<String, String> verify(
      String action, String resourceType, String resourceId, Object body, String assertionHeader);

  /** True when the operator exists. */
  boolean exists(UUID operatorId);

  /**
   * Revokes every passkey of the operator, returns it to pending and ends its admin sessions
   * (approved credential reset); returns the number of revoked keys.
   */
  int resetCredentials(UUID operatorId);

  /** The operator's status: {@code pending}, {@code active} or {@code disabled}. */
  Optional<String> status(UUID operatorId);

  /** What an activation request is bound to: the status generation and the active key ids. */
  record Activation(long generation, List<UUID> credentialIds) {

    public Activation {
      credentialIds = List.copyOf(credentialIds);
    }
  }

  /** The operator's current activation basis, if it exists. */
  Optional<Activation> activationBasis(UUID operatorId);

  /**
   * Activates the operator with the approved roles (approved activation, review 1.3c H1), only
   * while its status generation and active key set are those the request named (re-review N-M1);
   * false otherwise.
   */
  boolean activate(UUID operatorId, List<String> roles, List<UUID> credentialIds, long generation);

  /**
   * True when the operator may act with the role now (active, role approved, an active key); the
   * row stays share-locked until the admin transaction ends.
   */
  boolean mayAct(UUID operatorId, String role);

  /** The roles a platform_admin approved for the operator. */
  Set<String> approvedRoles(UUID operatorId);
}
