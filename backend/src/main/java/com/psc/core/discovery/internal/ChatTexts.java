package com.psc.core.discovery.internal;

import com.psc.core.shared.security.EnvelopeEncryptor;
import com.psc.core.shared.security.TenantContextHolder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Chat texts and quoted passages at rest: encrypted, each bound to its tenant and its row. */
@Component
class ChatTexts {

  private final EnvelopeEncryptor encryptor;

  ChatTexts(EnvelopeEncryptor encryptor) {
    this.encryptor = encryptor;
  }

  byte[] seal(UUID rowId, String text) {
    return encryptor.encrypt(text.getBytes(StandardCharsets.UTF_8), purpose(rowId));
  }

  /** Empty when the text cannot be read any more, for example after its key was replaced. */
  Optional<String> open(UUID rowId, byte[] sealed) {
    try {
      return Optional.of(
          new String(encryptor.decrypt(sealed, purpose(rowId)), StandardCharsets.UTF_8));
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }

  private static String purpose(UUID rowId) {
    return "chat:" + TenantContextHolder.require().tenantId() + ":" + rowId;
  }
}
