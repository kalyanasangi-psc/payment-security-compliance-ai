package com.psc.core.retrieval.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.retrieval.Retrieval;
import com.psc.core.retrieval.internal.persistence.SearchStore;
import com.psc.core.retrieval.internal.persistence.SearchStore.Hit;
import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Searches for people and for AI runs. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class SearchService implements Retrieval {

  record EvidenceFound(List<Hit> items, int notSearchable) {

    EvidenceFound {
      items = List.copyOf(items);
    }
  }

  record GuidanceFound(String packId, String packVersion, boolean available, List<Guidance> items) {

    GuidanceFound {
      items = List.copyOf(items);
    }
  }

  private static final int FOR_PEOPLE = 20;

  /** The state of a statement that ran into its time limit. */
  private static final String CANCELLED = "57014";

  private final Semaphore searching = new Semaphore(3);

  private final SearchStore store;
  private final PackCatalogue packs;
  private final VersionLookup versions;
  private final AuditLog audit;

  SearchService(SearchStore store, PackCatalogue packs, VersionLookup versions, AuditLog audit) {
    this.store = store;
    this.packs = packs;
    this.versions = versions;
    this.audit = audit;
  }

  /** In one assessment, or in every one the caller may open if it is null. */
  EvidenceFound evidence(UUID assessmentId, String query) {
    if (assessmentId != null) {
      visible(assessmentId);
    }
    // Every piece in reach is looked at; few at a time, so that nobody uses up the database.
    if (!searching.tryAcquire()) {
      throw busy();
    }
    List<Hit> hits;
    try {
      hits = limited(() -> store.hits(assessmentId, query, FOR_PEOPLE));
    } finally {
      searching.release();
    }
    // That there was a search, never what for.
    if (assessmentId == null) {
      audit.record(
          "searchEvidence",
          AuditOutcome.SUCCESS,
          "tenant",
          TenantContextHolder.require().tenantId().toString(),
          Map.of());
    } else {
      searched("searchEvidence", assessmentId);
    }
    return new EvidenceFound(hits, store.notSearchable(assessmentId));
  }

  /** In the pack version the assessment is pinned to. */
  GuidanceFound guidance(UUID assessmentId, String query) {
    VersionContext version = visible(assessmentId);
    PackCatalogue.PackVersion pack =
        packs.version(version.packVersionId()).orElseThrow(ApiException::notFound);
    boolean available = packs.fullTextPermitted(pack.versionId());
    List<Guidance> found = guidance(pack.versionId(), null, query, FOR_PEOPLE);
    searched("searchKnowledge", assessmentId);
    return new GuidanceFound(pack.packId(), pack.packVersion(), available, found);
  }

  @Override
  public List<Passage> passages(
      UUID assessmentId, UUID versionId, Set<String> requirementIds, String query, int limit) {
    return limited(() -> store.passages(assessmentId, versionId, requirementIds, query, limit));
  }

  @Override
  public List<Guidance> guidance(
      UUID packVersionId, String requirementId, String query, int limit) {
    return packs.fullTextPermitted(packVersionId)
        ? store.guidance(packVersionId, requirementId, query, limit)
        : List.of();
  }

  @Override
  public Optional<Guidance> cited(UUID packVersionId, String ref) {
    return packs.fullTextPermitted(packVersionId)
        ? store.section(packVersionId, ref)
        : Optional.empty();
  }

  private <T> T limited(Supplier<T> search) {
    store.limitTime();
    try {
      return search.get();
    } catch (DataAccessException e) {
      if (CANCELLED.equals(DatabaseRefusals.sqlState(e))) {
        throw busy();
      }
      throw e;
    }
  }

  private static ApiException busy() {
    return new ApiException(
        HttpStatus.SERVICE_UNAVAILABLE, "TRY_AGAIN", "The search takes too long now. Try again");
  }

  private void searched(String action, UUID assessmentId) {
    audit.record(action, AuditOutcome.SUCCESS, "assessment", assessmentId.toString(), Map.of());
  }

  private VersionContext visible(UUID assessmentId) {
    return versions
        .current(assessmentId)
        .filter(v -> TenantContextHolder.require().canAccess(v.productId(), v.assessmentId()))
        .orElseThrow(ApiException::notFound);
  }
}
