package com.psc.core.identityaccess.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * For whom an assessment is led, read through the definer function {@code led_assessment_person}
 * (V50), which needs the lease.
 */
@Component
public class LedAssessmentPersons {

  /** The company and the person of a led assessment. */
  public record Person(UUID tenantId, UUID userId, UUID membershipId) {}

  private final TenantJdbc jdbc;

  LedAssessmentPersons(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** Empty for another lease. Runs in its own transaction. */
  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
  public Optional<Person> of(UUID versionId, UUID lease) {
    return jdbc.sql("SELECT tenant, person, person_membership FROM led_assessment_person(:v, :l)")
        .param("v", versionId)
        .param("l", lease)
        .query((rs, n) ->
            new Person(
                rs.getObject("tenant", UUID.class),
                rs.getObject("person", UUID.class),
                rs.getObject("person_membership", UUID.class)))
        .optional();
  }
}
