package com.psc.core.notification.internal;

import com.psc.core.notification.NoticeKind;
import com.psc.core.notification.internal.persistence.EmailStore;
import com.psc.core.notification.internal.persistence.EmailStore.Claimed;
import com.psc.core.shared.events.EventScheduler;
import java.io.IOException;
import java.net.URI;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Sends queued emails. Each is leased for ten minutes when it is claimed, handed over outside any
 * transaction and then recorded as sent; one that fails is tried again after its lease, eight times
 * at most. A crash between the last two steps sends an email twice, never not at all.
 */
@Component
class EmailDelivery {

  private static final Logger LOG = LoggerFactory.getLogger(EmailDelivery.class);
  private static final int BATCH = 20;

  private final EmailStore store;
  private final Optional<MailSender> sender;
  private final String portal;

  EmailDelivery(
      EmailStore store,
      Optional<MailSender> sender,
      Environment environment,
      @Value("${psc.notification.email.enabled:false}") boolean enabled,
      @Value("${psc.notification.email.portal-url}") String portalUrl) {
    if (enabled && sender.isEmpty()) {
      throw new IllegalStateException(
          "psc.notification.email.enabled needs a mail sender; there is none for this environment");
    }
    if (enabled) {
      URI portal = URI.create(portalUrl);
      boolean here = environment.acceptsProfiles(Profiles.of("local | test"));
      if (portal.getHost() == null
          || !("https".equals(portal.getScheme()) || (here && "http".equals(portal.getScheme())))) {
        throw new IllegalStateException(
            "Emails need the portal's full https address (psc.notification.email.portal-url)");
      }
    }
    this.store = store;
    this.sender = enabled ? sender : Optional.empty();
    this.portal = portalUrl.endsWith("/") ? portalUrl : portalUrl + "/";
  }

  @Scheduled(
      scheduler = EventScheduler.NAME,
      initialDelayString = "${psc.notification.email.interval:PT30S}",
      fixedDelayString = "${psc.notification.email.interval:PT30S}")
  void deliver() {
    if (sender.isEmpty()) {
      return;
    }
    for (Claimed email : store.claim(BATCH)) {
      NoticeKind kind = NoticeKind.fromCode(email.kind()).orElse(null);
      if (kind == null) {
        continue; // written by a newer program; given up after its attempts
      }
      NoticeTexts.Email text =
          NoticeTexts.email(
              kind,
              email.company(),
              portal + (kind == NoticeKind.INVITATION ? "invitations" : "notifications"));
      try {
        sender
            .get()
            .send(
                new MailSender.Message(
                    email.id().toString(), email.address(), text.subject(), text.body()));
      } catch (IOException e) {
        // The message of the exception may name the address.
        LOG.warn("Email {} was not taken over: {}", email.id(), e.getClass().getSimpleName());
        continue;
      }
      store.settle(email.id());
    }
  }
}
