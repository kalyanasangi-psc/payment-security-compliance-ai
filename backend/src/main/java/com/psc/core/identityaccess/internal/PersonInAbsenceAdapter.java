package com.psc.core.identityaccess.internal;

import com.psc.core.identityaccess.PersonInAbsence;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.MembershipRef;
import com.psc.core.identityaccess.internal.persistence.LedAssessmentPersons;
import com.psc.core.identityaccess.internal.persistence.LedAssessmentPersons.Person;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** {@link PersonInAbsence} over the row of a led assessment (V50). */
@Component
class PersonInAbsenceAdapter implements PersonInAbsence {

  /** What Core may do for the person; they must have every one of these rights themselves. */
  private static final List<Action> NEEDED =
      List.of(
          Action.SET_AI_LEAD,
          Action.START_AGENT_RUN,
          Action.TRANSITION_ASSESSMENT_LIFECYCLE,
          Action.CREATE_EVIDENCE_REQUEST,
          Action.GENERATE_REPORT);

  private final LedAssessmentPersons persons;
  private final IdentityRepository identities;
  private final TransactionTemplate transactions;

  PersonInAbsenceAdapter(
      LedAssessmentPersons persons,
      IdentityRepository identities,
      TransactionTemplate transactions) {
    this.persons = persons;
    this.identities = identities;
    this.transactions = transactions;
  }

  @Override
  public <T> Optional<T> call(
      UUID versionId, UUID lease, Supplier<T> work, Supplier<T> notAllowed) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("a person is not bound inside a transaction");
    }
    Optional<Person> found = persons.of(versionId, lease);
    if (found.isEmpty()) {
      return Optional.empty();
    }
    Person person = found.get();
    Optional<TenantContext> context =
        TenantContextHolder.callInTenant(
            person.tenantId(),
            () -> transactions.execute(s -> present(person)));
    return Optional.of(
        context
            .map(c -> TenantContextHolder.callAs(c, work))
            .orElseGet(() -> TenantContextHolder.callInTenant(person.tenantId(), notAllowed)));
  }

  /** The person as they are now, if they still have all the rights. */
  private Optional<TenantContext> present(Person person) {
    return identities
        .activeMembership(person.membershipId(), person.userId())
        .filter(m -> m.tenantId().equals(person.tenantId()))
        // Somebody limited to single assessments never has Core lead one.
        .filter(m -> m.assessmentIds().isEmpty())
        .map(m -> contextOf(person, m))
        .filter(c -> NEEDED.stream().allMatch(a -> c.hasAnyRole(a.roles())));
  }

  private static TenantContext contextOf(Person person, MembershipRef membership) {
    return new TenantContext(
        person.tenantId(),
        Optional.of(person.userId()),
        Optional.of(person.membershipId()),
        membership.roles().stream()
            .map(Role::fromCode)
            .flatMap(Optional::stream)
            .collect(Collectors.toUnmodifiableSet()),
        membership.tenantWide(),
        membership.productIds());
  }
}
