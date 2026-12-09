package com.psc.core.identityaccess.internal;

import com.psc.core.identityaccess.internal.crypto.EnvelopeEncryptor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.stereotype.Component;

/**
 * Keeps the IdP access and refresh tokens in the server-side session, encrypted with the envelope
 * encryptor (ADR-0028). The browser never sees them; ID tokens are not kept.
 */
@Component
class EncryptedSessionAuthorizedClientRepository implements OAuth2AuthorizedClientRepository {

  static final String ATTRIBUTE = "psc.idp.tokens";
  private static final String PURPOSE = "idp-tokens";
  private static final int MAX_FIELD = 16 * 1024;

  private final ClientRegistrationRepository registrations;
  private final EnvelopeEncryptor encryptor;

  EncryptedSessionAuthorizedClientRepository(
      ClientRegistrationRepository registrations, EnvelopeEncryptor encryptor) {
    this.registrations = registrations;
    this.encryptor = encryptor;
  }

  @Override
  @SuppressWarnings("unchecked")
  public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(
      String clientRegistrationId, Authentication principal, HttpServletRequest request) {
    HttpSession session = request.getSession(false);
    if (session == null || !(session.getAttribute(ATTRIBUTE) instanceof byte[] sealed)) {
      return null;
    }
    ClientRegistration registration = registrations.findByRegistrationId(clientRegistrationId);
    if (registration == null) {
      return null;
    }
    return (T) read(registration, principal.getName(), encryptor.decrypt(sealed, PURPOSE));
  }

  @Override
  public void saveAuthorizedClient(
      OAuth2AuthorizedClient client,
      Authentication principal,
      HttpServletRequest request,
      HttpServletResponse response) {
    request.getSession(true).setAttribute(ATTRIBUTE, encryptor.encrypt(write(client), PURPOSE));
  }

  @Override
  public void removeAuthorizedClient(
      String clientRegistrationId,
      Authentication principal,
      HttpServletRequest request,
      HttpServletResponse response) {
    HttpSession session = request.getSession(false);
    if (session != null) {
      session.removeAttribute(ATTRIBUTE);
    }
  }

  private static byte[] write(OAuth2AuthorizedClient client) {
    OAuth2AccessToken access = client.getAccessToken();
    OAuth2RefreshToken refresh = client.getRefreshToken();
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      writeString(out, access.getTokenValue());
      out.writeLong(epoch(access.getIssuedAt()));
      out.writeLong(epoch(access.getExpiresAt()));
      writeString(out, String.join(" ", access.getScopes()));
      writeString(out, refresh == null ? "" : refresh.getTokenValue());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return bytes.toByteArray();
  }

  private static OAuth2AuthorizedClient read(
      ClientRegistration registration, String principalName, byte[] data) {
    try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
      String accessValue = readString(in);
      Instant issuedAt = instant(in.readLong());
      Instant expiresAt = instant(in.readLong());
      String scopes = readString(in);
      String refreshValue = readString(in);
      Set<String> scopeSet =
          scopes.isEmpty() ? Set.of() : new LinkedHashSet<>(Set.of(scopes.split(" ")));
      OAuth2AccessToken access =
          new OAuth2AccessToken(
              OAuth2AccessToken.TokenType.BEARER, accessValue, issuedAt, expiresAt, scopeSet);
      OAuth2RefreshToken refresh =
          refreshValue.isEmpty() ? null : new OAuth2RefreshToken(refreshValue, null);
      return new OAuth2AuthorizedClient(registration, principalName, access, refresh);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void writeString(DataOutputStream out, String value) throws IOException {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static String readString(DataInputStream in) throws IOException {
    int length = in.readInt();
    if (length < 0 || length > MAX_FIELD) {
      throw new IOException("field too long");
    }
    return new String(in.readNBytes(length), StandardCharsets.UTF_8);
  }

  private static long epoch(Instant instant) {
    return instant == null ? -1 : instant.getEpochSecond();
  }

  private static Instant instant(long epoch) {
    return epoch < 0 ? null : Instant.ofEpochSecond(epoch);
  }
}
