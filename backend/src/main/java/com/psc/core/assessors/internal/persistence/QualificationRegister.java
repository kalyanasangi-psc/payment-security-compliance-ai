package com.psc.core.assessors.internal.persistence;

import com.psc.core.assessors.AssessorQualifications;
import com.psc.core.shared.persistence.AdminDatabase;
import com.psc.core.transition.Guardrails;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** {@link AssessorQualifications} as {@code psc_admin}, through the definer functions of V40. */
@Component
class QualificationRegister implements AssessorQualifications {

  private final AdminDatabase db;
  private final Guardrails guardrails;

  QualificationRegister(AdminDatabase db, Guardrails guardrails) {
    this.db = db;
    this.guardrails = guardrails;
  }

  @Override
  public List<Recorded> recorded(UUID userId, String packId) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "SELECT id, user_id, pack_id, qualification, sample, verified_until, recorded_at,"
                    + " withdrawn_at FROM assessor_qualification"
                    + " WHERE (CAST(:u AS uuid) IS NULL OR user_id = :u)"
                    + " AND (CAST(:p AS text) IS NULL OR pack_id = :p)"
                    + " ORDER BY recorded_at DESC, id LIMIT 200")
            .param("u", userId, java.sql.Types.OTHER)
            .param("p", packId, java.sql.Types.VARCHAR)
            .query((rs, n) ->
                new Recorded(
                    rs.getObject("id", UUID.class),
                    rs.getObject("user_id", UUID.class),
                    rs.getString("pack_id"),
                    rs.getString("qualification"),
                    rs.getBoolean("sample"),
                    rs.getObject("verified_until", LocalDate.class),
                    rs.getObject("recorded_at", OffsetDateTime.class),
                    rs.getObject("withdrawn_at", OffsetDateTime.class)))
            .list());
  }

  @Override
  public Optional<String> refusal(
      UUID userId, String packId, boolean sample, List<UUID> operators) {
    return db.inTransaction(jdbc ->
        Optional.ofNullable(
                jdbc.sql(
                        "SELECT coalesce(admin_qualification_refusal(:u, :p, :s,"
                            + " CAST(:o AS uuid[])), '')")
                    .param("u", userId)
                    .param("p", packId)
                    .param("s", sample)
                    .param("o", operators.toArray(UUID[]::new))
                    .query(String.class)
                    .single())
            .filter(r -> !r.isEmpty()));
  }

  @Override
  public boolean mayBePrinted(String qualification) {
    return guardrails.freeText(qualification).isEmpty();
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
