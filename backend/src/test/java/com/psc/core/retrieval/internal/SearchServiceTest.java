package com.psc.core.retrieval.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.psc.core.audit.AuditLog;
import com.psc.core.retrieval.internal.persistence.SearchStore;
import com.psc.core.shared.web.ApiException;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.UncategorizedSQLException;

/** What keeps one person's searches from using up the database. */
class SearchServiceTest {

  private final SearchStore store = mock(SearchStore.class);
  private final SearchService search = new SearchService(store, null, null, mock(AuditLog.class));

  private void refused() {
    assertThatThrownBy(() -> search.evidence(null, "word"))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
              assertThat(e.code()).isEqualTo("TRY_AGAIN");
            });
  }

  @Test
  void aSearchThatTakesTooLongIsRefusedAndGivesItsPlaceBack() {
    when(store.hits(isNull(), anyString(), anyInt()))
        .thenThrow(new UncategorizedSQLException("q", null, new SQLException("late", "57014")));
    for (int i = 0; i < 5; i++) {
      refused();
    }
  }

  @Test
  void onlyThreeSearchesRunAtOnce() throws Exception {
    CountDownLatch started = new CountDownLatch(3);
    CountDownLatch release = new CountDownLatch(1);
    when(store.hits(any(), anyString(), anyInt()))
        .thenAnswer(i -> {
          started.countDown();
          release.await(10, TimeUnit.SECONDS);
          throw new IllegalStateException("enough");
        });
    try (ExecutorService pool = Executors.newFixedThreadPool(3)) {
      Future<?>[] running = new Future<?>[3];
      for (int i = 0; i < 3; i++) {
        running[i] = pool.submit(() -> search.evidence(null, "word"));
      }
      assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
      refused();
      release.countDown();
      for (Future<?> f : running) {
        assertThatThrownBy(f::get).hasRootCauseMessage("enough");
      }
    }
  }
}
