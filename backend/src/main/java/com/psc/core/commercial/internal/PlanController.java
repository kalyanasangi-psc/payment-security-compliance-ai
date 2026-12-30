package com.psc.core.commercial.internal;

import com.psc.core.commercial.internal.PlanService.PlanPage;
import com.psc.core.commercial.internal.PlanService.StatementView;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.Scopes;
import com.psc.core.shared.web.Page;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The company's plan and its closed months. */
@RestController
@RequestMapping("/api/v1")
class PlanController {

  private final PlanService plans;

  PlanController(PlanService plans) {
    this.plans = plans;
  }

  @GetMapping("/plan")
  @Authz("getPlan")
  @Transactional(readOnly = true)
  public PlanPage getPlan() {
    Scopes.requireTenantWide();
    return plans.page();
  }

  @GetMapping("/statements")
  @Authz("listStatements")
  @Transactional(readOnly = true)
  public Page<StatementView> listStatements(
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    Scopes.requireTenantWide();
    return plans.statements(limit, cursor);
  }
}
