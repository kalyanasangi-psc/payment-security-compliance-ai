package com.psc.core.identityaccess.internal;

import com.psc.core.identityaccess.Members;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.MembershipRef;
import com.psc.core.identityaccess.internal.persistence.RecoveryStore;
import com.psc.core.identityaccess.internal.persistence.SignatoryStore;
import com.psc.core.shared.security.Role;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link Members} backed by the membership table (active tenant only, via RLS). */
@Service
class MemberDirectory implements Members {

  private final IdentityRepository repository;
  private final RecoveryStore recoveries;
  private final SignatoryStore signatories;

  MemberDirectory(
      IdentityRepository repository, RecoveryStore recoveries, SignatoryStore signatories) {
    this.repository = repository;
    this.signatories = signatories;
    this.recoveries = recoveries;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Member> activeMember(UUID userId) {
    return repository.activeMembershipOfUser(userId).map(m -> member(userId, m));
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Map<UUID, String> emails(Set<UUID> userIds) {
    return userIds.isEmpty() ? Map.of() : repository.emails(userIds);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Set<UUID> samePeople(Set<UUID> userIds) {
    return repository.samePeople(userIds);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Contact> activeContacts(UUID productId, Set<Role> roles) {
    return activeContacts(productId, null, roles);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Contact> activeContacts(UUID productId, UUID assessmentId, Set<Role> roles) {
    return repository
        .activeContacts(
            productId, assessmentId, roles.stream().map(Role::code).toArray(String[]::new))
        .stream()
        .map(c -> new Contact(member(c.userId(), c.membership()), c.email()))
        .toList();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Member> administrators() {
    return repository.administrators().stream()
        .map(c -> member(c.userId(), c.membership()))
        .toList();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<UUID> openRecoveryRequester(UUID recoveryRequestId) {
    return recoveries
        .byId(recoveryRequestId)
        .filter(r -> "pending".equals(r.status()))
        .map(RecoveryStore.Request::userId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean testingSignatory(UUID userId) {
    return repository
            .activeMembershipOfUser(userId)
            .filter(m -> m.tenantWide() && TestingSignatories.maySign(m.roles()))
            .isPresent()
        && signatories.live().stream().anyMatch(s -> s.confirmed() && s.userId().equals(userId));
  }

  private static Member member(UUID userId, MembershipRef m) {
    return new Member(
        userId,
        m.roles().stream()
            .map(Role::fromCode)
            .flatMap(Optional::stream)
            .collect(Collectors.toUnmodifiableSet()),
        m.tenantWide(),
        m.productIds(),
        m.assessmentIds());
  }
}
