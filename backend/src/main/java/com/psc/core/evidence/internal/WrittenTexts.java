package com.psc.core.evidence.internal;

import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Reasons;
import com.psc.core.transition.Guardrails;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** What people write into a record: refused with data or words that may not be stored. */
@Component
class WrittenTexts {

  private final Guardrails guardrails;

  WrittenTexts(Guardrails guardrails) {
    this.guardrails = guardrails;
  }

  /** Each text alone, and all of them as people read them one after the other. */
  void require(String... texts) {
    List<String> all = List.of(texts);
    if (!all.stream().allMatch(Reasons::visible)) {
      throw ApiException.badRequest("INVALID_REQUEST", "A text shows nothing");
    }
    List<Map<String, String>> violations = new ArrayList<>();
    all.forEach(text -> violations.addAll(guardrails.freeText(text)));
    if (violations.isEmpty()) {
      violations.addAll(guardrails.entries(all));
    }
    if (!violations.isEmpty()) {
      throw ApiException.rejected(
          "Rejected by compliance guardrails", violations.stream().distinct().toList());
    }
  }
}
