package com.psc.core.notification.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.Members.Member;
import com.psc.core.notification.NoticeKind;
import com.psc.core.notification.internal.persistence.NotificationStore;
import com.psc.core.notification.internal.persistence.NotificationStore.Row;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The signed-in person's own notices and email choices. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class NotificationService {

  /** The unread count stops here; the portal then shows "99+". */
  static final int COUNTED = 100;

  record NoticeView(
      UUID notificationId,
      String kind,
      String text,
      String subjectKind,
      UUID subjectId,
      UUID assessmentId,
      UUID organizationId,
      String requirementId,
      String createdAt,
      boolean read) {}

  record Unread(int count, boolean more) {}

  record Preference(String kind, String text, boolean email, boolean changeable) {}

  record Preferences(boolean emailEnabled, List<Preference> items) {

    Preferences {
      items = List.copyOf(items);
    }
  }

  private final NotificationStore store;
  private final NoticeSources sources;
  private final AuditLog audit;
  private final boolean emailEnabled;

  NotificationService(
      NotificationStore store,
      NoticeSources sources,
      AuditLog audit,
      @Value("${psc.notification.email.enabled:false}") boolean emailEnabled) {
    this.store = store;
    this.sources = sources;
    this.audit = audit;
    this.emailEnabled = emailEnabled;
  }

  /** A page may hold fewer notices than asked for: those that no longer concern the person go. */
  Page<NoticeView> list(Integer limit, String cursor) {
    int size = Cursors.limit(limit);
    Cursors.TimeKey before = Cursors.decodeTimeKey(cursor).orElse(null);
    List<Row> rows =
        store.page(
            before == null ? null : before.time(), before == null ? null : before.id(), size + 1);
    String next = null;
    if (rows.size() > size) {
      rows = rows.subList(0, size);
      Row last = rows.get(size - 1);
      next = Cursors.encode(last.createdAt(), last.id());
    }
    return new Page<>(current(rows).stream().map(NotificationService::view).toList(), next);
  }

  Unread unread() {
    // What no longer concerns the person is not asked about again; older ones move up.
    for (int round = 0; round < 3; round++) {
      List<Row> rows = store.unread(COUNTED);
      List<Row> current = current(rows);
      if (current.size() < rows.size()) {
        store.markRead(
            rows.stream().filter(r -> !current.contains(r)).map(Row::id).toArray(UUID[]::new));
      }
      if (!current.isEmpty() || rows.size() < COUNTED) {
        return new Unread(current.size(), rows.size() == COUNTED);
      }
    }
    return new Unread(0, true);
  }

  void read(UUID id) {
    if (!store.exists(id)) {
      throw ApiException.notFound();
    }
    store.markRead(id);
  }

  void readAll() {
    store.markAllRead();
  }

  Preferences preferences() {
    Map<String, Boolean> chosen = store.preferences();
    return new Preferences(
        emailEnabled,
        Arrays.stream(NoticeKind.values())
            .filter(k -> k != NoticeKind.INVITATION)
            .map(k ->
                new Preference(
                    k.code(),
                    k.text(),
                    k.security() || chosen.getOrDefault(k.code(), true),
                    !k.security()))
            .toList());
  }

  Preferences prefer(Map<String, Boolean> email) {
    UUID me = me().userId();
    Map<String, String> changed = new TreeMap<>();
    for (Map.Entry<String, Boolean> e : email.entrySet()) {
      NoticeKind kind =
          NoticeKind.fromCode(e.getKey())
              .filter(k -> !k.security())
              .orElseThrow(() ->
                  ApiException.badRequest("INVALID_REQUEST", "This email cannot be switched"));
      store.prefer(me, kind, e.getValue());
      changed.put(kind.code(), e.getValue().toString());
    }
    audit.record(
        "updateNotificationPreferences",
        AuditOutcome.SUCCESS,
        "notification_preference",
        me.toString(),
        changed);
    return preferences();
  }

  /** The rows whose subject the person may open now and that still concern them, in order. */
  private List<Row> current(List<Row> rows) {
    Member me = me();
    record Group(String subjectKind, NoticeKind kind) {}
    Map<Group, Set<UUID>> asked = new HashMap<>();
    for (Row row : rows) {
      asked
          .computeIfAbsent(new Group(row.subjectKind(), row.kind()), g -> new HashSet<>())
          .add(row.subjectId());
    }
    Map<Group, Set<UUID>> allowed = new HashMap<>();
    asked.forEach((g, ids) ->
        allowed.put(
            g,
            sources.of(g.subjectKind()).map(s -> s.current(me, g.kind(), ids)).orElse(Set.of())));
    List<Row> kept = new ArrayList<>();
    for (Row row : rows) {
      if (allowed.get(new Group(row.subjectKind(), row.kind())).contains(row.subjectId())) {
        kept.add(row);
      }
    }
    return kept;
  }

  private static Member me() {
    TenantContext context = TenantContextHolder.require();
    return new Member(
        context.userId().orElseThrow(ApiException::unauthorized),
        context.roles(),
        context.tenantWide(),
        context.productScope());
  }

  private static NoticeView view(Row r) {
    return new NoticeView(
        r.id(),
        r.kind().code(),
        NoticeTexts.notice(r.kind(), r.requirementId()),
        r.subjectKind(),
        r.subjectId(),
        r.assessmentId(),
        r.organizationId(),
        r.requirementId(),
        r.createdAt().toInstant().toString(),
        r.read());
  }
}
