package com.psc.core.commercial.internal.persistence;

import com.psc.core.commercial.PlanAdministration;
import com.psc.core.shared.persistence.AdminDatabase;
import com.psc.core.shared.web.CorrelationId;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** {@link PlanAdministration} as {@code psc_admin}. */
@Component
class PlanRegister implements PlanAdministration {

  private final AdminDatabase db;

  PlanRegister(AdminDatabase db) {
    this.db = db;
  }

  @Override
  public List<Plan> plans() {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "SELECT plan_id, version_no, name, sample, currency, price_cents,"
                    + " standard_price_cents, trial_days FROM plan_version"
                    + " ORDER BY plan_id, version_no DESC")
            .query((rs, n) ->
                new Plan(
                    rs.getString("plan_id"),
                    rs.getInt("version_no"),
                    rs.getString("name"),
                    rs.getBoolean("sample"),
                    rs.getString("currency"),
                    rs.getLong("price_cents"),
                    rs.getLong("standard_price_cents"),
                    rs.getInt("trial_days")))
            .list());
  }

  @Override
  public String refusal(
      UUID tenantId, String planId, int planVersion, boolean trial, LocalDate endsOn) {
    Plan plan =
        plans().stream()
            .filter(p -> p.planId().equals(planId) && p.planVersion() == planVersion)
            .findFirst()
            .orElse(null);
    if (plan == null) {
      return "UNKNOWN_PLAN";
    }
    if (endsOn != null && (trial || endsOn.isBefore(LocalDate.now(ZoneOffset.UTC)))) {
      return "INVALID_END";
    }
    if (trial && plan.trialDays() == 0) {
      return "NO_TRIAL";
    }
    return db.inTransaction(jdbc -> {
      boolean known =
          jdbc.sql("SELECT EXISTS (SELECT 1 FROM tenant WHERE id = :t AND status = 'active')")
              .param("t", tenantId)
              .query(Boolean.class)
              .single();
      if (!known) {
        return "UNKNOWN_TENANT";
      }
      boolean used =
          jdbc.sql("SELECT EXISTS (SELECT 1 FROM subscription WHERE tenant_id = :t AND trial)")
              .param("t", tenantId)
              .query(Boolean.class)
              .single();
      if (trial && used) {
        return "TRIAL_USED";
      }
      boolean otherCurrency =
          jdbc.sql(
                  "SELECT EXISTS (SELECT 1 FROM subscription s JOIN plan_version o"
                      + " ON o.id = s.plan_version_id WHERE s.tenant_id = :t AND o.currency <> :c)")
              .param("t", tenantId)
              .param("c", plan.currency())
              .query(Boolean.class)
              .single();
      return otherCurrency ? "CURRENCY_CHANGE" : null;
    });
  }

  @Override
  public UUID assign(UUID requestId, UUID approvedBy, String rationale) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT admin_assign_plan(:r, :o, :why, :c)")
            .param("r", requestId)
            .param("o", approvedBy)
            .param("why", rationale)
            .param("c", CorrelationId.current())
            .query(UUID.class)
            .single());
  }
}
