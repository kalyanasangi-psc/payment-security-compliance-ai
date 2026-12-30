package com.psc.core.commercial.internal;

import com.psc.core.commercial.Quota;
import com.psc.core.commercial.internal.persistence.QuotaStore;
import com.psc.core.commercial.internal.persistence.QuotaStore.Month;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.Scopes;
import java.util.Arrays;
import java.util.List;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** What the company uses, and its limits. */
@RestController
@RequestMapping("/api/v1/usage")
class UsageController {

  record LimitView(String quota, long used, long limit, String resetsAt) {}

  record UsageView(
      List<LimitView> limits,
      long requestsPerMinutePerson,
      long requestsPerMinuteCompany,
      List<Month> months) {

    UsageView {
      limits = List.copyOf(limits);
      months = List.copyOf(months);
    }
  }

  private final QuotaService quotas;
  private final Limits limits;
  private final QuotaStore store;

  UsageController(QuotaService quotas, Limits limits, QuotaStore store) {
    this.quotas = quotas;
    this.limits = limits;
    this.store = store;
  }

  @GetMapping
  @Authz("getUsage")
  @Transactional(readOnly = true)
  public UsageView get() {
    Scopes.requireTenantWide();
    return new UsageView(
        Arrays.stream(Quota.values())
            .map(q ->
                new LimitView(
                    q.code(),
                    quotas.used(q),
                    limits.of(q),
                    q == Quota.AI_COST ? quotas.nextMonth().toString() : null))
            .toList(),
        limits.requests().person(),
        limits.requests().company(),
        store.months());
  }
}
