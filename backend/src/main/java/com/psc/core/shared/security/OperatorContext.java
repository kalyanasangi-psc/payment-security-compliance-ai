package com.psc.core.shared.security;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The signed-in platform operator on the admin listener (ADR-0034 §3). Built by Core from the admin
 * session only; operators have no tenant and no tenant context.
 *
 * @param identities namespaced identities used for separation of duties against pack authors and
 *     approvers: {@code workforce:<IdP subject>} (exact) and, when verified, {@code
 *     email:<lower-case address>} (ADR-0033 amendment 1)
 * @param roles effective roles: the IdP groups at sign-in intersected with the roles a different
 *     platform_admin approved (re-review N-M1); for a pending operator, the IdP roles (it may only
 *     use the actions allowed while pending)
 * @param active whether the operator is active (read from the database on every request; pending
 *     operators may only enrol a key and request activation, review 1.3c H1)
 * @param idpRoles the roles the workforce IdP asserted at sign-in (what an activation asks for)
 */
public record OperatorContext(
    UUID operatorId,
    Set<OperatorRole> roles,
    Set<String> identities,
    boolean active,
    Set<OperatorRole> idpRoles) {

  public OperatorContext {
    Objects.requireNonNull(operatorId, "operatorId");
    roles = Set.copyOf(roles);
    identities = Set.copyOf(identities);
    idpRoles = Set.copyOf(idpRoles);
  }

  public boolean hasAnyRole(Set<OperatorRole> allowed) {
    return roles.stream().anyMatch(allowed::contains);
  }
}
