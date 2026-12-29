package com.psc.core.retrieval.internal;

import com.psc.core.retrieval.internal.SearchService.EvidenceFound;
import com.psc.core.retrieval.internal.SearchService.GuidanceFound;
import com.psc.core.shared.security.Authz;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Searches by POST: what somebody looks for must not appear in addresses or access logs. */
@RestController
@RequestMapping("/api/v1")
class SearchController {

  record EvidenceQuery(@NotBlank @Size(max = 500) String query, UUID assessmentId) {}

  record KnowledgeQuery(@NotBlank @Size(max = 500) String query) {}

  private final SearchService search;

  SearchController(SearchService search) {
    this.search = search;
  }

  @PostMapping("/evidence/search")
  @Authz("searchEvidence")
  @Transactional
  public EvidenceFound evidence(@Valid @RequestBody EvidenceQuery request) {
    return search.evidence(request.assessmentId(), clean(request.query()));
  }

  @PostMapping("/assessments/{assessmentId}/knowledge/search")
  @Authz("searchKnowledge")
  @Transactional
  public GuidanceFound knowledge(
      @PathVariable UUID assessmentId, @Valid @RequestBody KnowledgeQuery request) {
    return search.guidance(assessmentId, clean(request.query()));
  }

  /** The database refuses the null character in texts. */
  static String clean(String query) {
    return query.replace('\u0000', ' ');
  }
}
