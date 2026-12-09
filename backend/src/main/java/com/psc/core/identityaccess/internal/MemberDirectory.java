package com.psc.core.identityaccess.internal;

import com.psc.core.identityaccess.Members;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.shared.security.Role;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link Members} backed by the membership table (active tenant only, via RLS). */
@Service
class MemberDirectory implements Members {

  private final IdentityRepository repository;

  MemberDirectory(IdentityRepository repository) {
    this.repository = repository;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Member> activeMember(UUID userId) {
    return repository
        .activeMembershipOfUser(userId)
        .map(m ->
            new Member(
                userId,
                m.roles().stream()
                    .map(Role::fromCode)
                    .flatMap(Optional::stream)
                    .collect(Collectors.toUnmodifiableSet()),
                m.tenantWide(),
                m.productIds()));
  }
}
