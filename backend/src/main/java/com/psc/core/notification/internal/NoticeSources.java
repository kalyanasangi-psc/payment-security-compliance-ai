package com.psc.core.notification.internal;

import com.psc.core.notification.NoticeSource;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** The one source of each subject kind. */
@Component
class NoticeSources {

  private final Map<String, NoticeSource> byKind = new HashMap<>();

  NoticeSources(List<NoticeSource> sources) {
    for (NoticeSource source : sources) {
      for (String kind : source.subjectKinds()) {
        if (byKind.put(kind, source) != null) {
          throw new IllegalStateException("two notice sources for " + kind);
        }
      }
    }
  }

  Optional<NoticeSource> of(String subjectKind) {
    return Optional.ofNullable(byKind.get(subjectKind));
  }
}
