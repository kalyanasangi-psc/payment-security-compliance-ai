package com.psc.core.assessors.internal.persistence;

import com.psc.core.assessors.AssessorQualifications;
import com.psc.core.shared.persistence.AdminDatabase;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** {@link AssessorQualifications} as {@code psc_admin}, through the definer functions of V40. */
@Component
class QualificationRegister implements AssessorQualifications {

  private final AdminDatabase db;

  QualificationRegister(AdminDatabase db) {
    this.db = db;
  }

  @Override
  public boolean subjectExists(UUID userId, String packId) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT admin_assessor_subject_exists(:u, :p)")
            .param("u", userId)
            .param("p", packId)
            .query(Boolean.class)
            .single());
  }

  @Override
  public UUID record(UUID requestId, UUID approvedBy, String rationale) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT admin_record_assessor_qualification(:r, :o, :why)")
            .param("r", requestId)
            .param("o", approvedBy)
            .param("why", rationale)
            .query(UUID.class)
            .single());
  }

  @Override
  public boolean withdraw(UUID qualificationId, UUID operatorId, String reason) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT admin_withdraw_assessor_qualification(:q, :o, :why)")
            .param("q", qualificationId)
            .param("o", operatorId)
            .param("why", reason)
            .query(Boolean.class)
            .single());
  }
}
