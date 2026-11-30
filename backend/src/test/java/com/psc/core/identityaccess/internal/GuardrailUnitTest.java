package com.psc.core.identityaccess.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.csrf.DefaultCsrfToken;

/** Unit checks of session deserialization and the dev-only IdP resolver guard. */
class GuardrailUnitTest {

  private static byte[] serialize(Serializable value) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
      out.writeObject(value);
    }
    return bytes.toByteArray();
  }

  @Test
  void sessionDeserializationAcceptsWhatCoreStores() throws IOException {
    SecurityContextImpl context =
        new SecurityContextImpl(
            new PscAuthentication(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Instant.now()));
    assertThat(SessionSerialization.deserialize(serialize(context))).isEqualTo(context);
    DefaultCsrfToken csrf = new DefaultCsrfToken("X-CSRF-Token", "_csrf", "t");
    assertThat(SessionSerialization.deserialize(serialize(csrf))).isNotNull();
    assertThat(SessionSerialization.deserialize(serialize(new byte[] {1, 2, 3}))).isNotNull();
  }

  @Test
  void sessionDeserializationRejectsOtherClasses() throws IOException {
    byte[] date = serialize(new Date());
    assertThatThrownBy(() -> SessionSerialization.deserialize(date))
        .hasMessageContaining("session attribute rejected");
  }

  @Test
  void issuerClaimResolverRefusesNonDevProfiles() {
    assertThatThrownBy(() -> new IssuerClaimIdpResolver(new MockEnvironment()))
        .isInstanceOf(IllegalStateException.class);
    MockEnvironment prod = new MockEnvironment();
    prod.setActiveProfiles("prod");
    assertThatThrownBy(() -> new IssuerClaimIdpResolver(prod))
        .isInstanceOf(IllegalStateException.class);
    MockEnvironment test = new MockEnvironment();
    test.setActiveProfiles("test");
    assertThat(new IssuerClaimIdpResolver(test)).isNotNull();
  }
}
