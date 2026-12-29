package com.psc.core.notification.internal;

import com.psc.core.notification.internal.NotificationService.NoticeView;
import com.psc.core.notification.internal.NotificationService.Preferences;
import com.psc.core.notification.internal.NotificationService.Unread;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Page;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The signed-in person's notices. */
@RestController
@RequestMapping("/api/v1")
class NotificationController {

  /** Whether to send an email, per kind; kinds left out stay as they are. */
  record PreferenceChange(@NotNull @Size(min = 1, max = 20) Map<String, @NotNull Boolean> email) {}

  private final NotificationService service;

  NotificationController(NotificationService service) {
    this.service = service;
  }

  @GetMapping("/notifications")
  @Authz("listNotifications")
  @Transactional(readOnly = true)
  public Page<NoticeView> list(
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return service.list(limit, cursor);
  }

  @GetMapping("/notifications/unread")
  @Authz("countUnreadNotifications")
  @Transactional
  public Unread unread() {
    return service.unread();
  }

  @PutMapping("/notifications/read")
  @Authz("markAllNotificationsRead")
  @Transactional
  public ResponseEntity<Void> readAll() {
    service.readAll();
    return ResponseEntity.noContent().build();
  }

  @PutMapping("/notifications/{notificationId}/read")
  @Authz("markNotificationRead")
  @Transactional
  public ResponseEntity<Void> read(@PathVariable UUID notificationId) {
    service.read(notificationId);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/notification-preferences")
  @Authz("getNotificationPreferences")
  @Transactional(readOnly = true)
  public Preferences preferences() {
    return service.preferences();
  }

  @PatchMapping("/notification-preferences")
  @Authz("updateNotificationPreferences")
  @Transactional
  public Preferences prefer(@Valid @RequestBody PreferenceChange change) {
    return service.prefer(change.email());
  }
}
