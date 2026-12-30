package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.LookAgainService.Hint;
import com.psc.core.shared.security.Authz;
import java.util.List;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** What needs another look (FR-CONT-01 to 04). */
@RestController
@RequestMapping("/api/v1")
class LookAgainController {

  record Hints(List<Hint> items) {

    Hints {
      items = List.copyOf(items);
    }
  }

  private final LookAgainService service;

  LookAgainController(LookAgainService service) {
    this.service = service;
  }

  @GetMapping("/assessments/{assessmentId}/look-again")
  @Authz("listLookAgain")
  @Transactional(readOnly = true)
  public Hints listLookAgain(@PathVariable UUID assessmentId) {
    return new Hints(service.list(assessmentId));
  }
}
