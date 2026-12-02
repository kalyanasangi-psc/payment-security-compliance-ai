package com.psc.core.identityaccess.internal;

import com.psc.core.identityaccess.internal.crypto.EnvelopeEncryptor;
import com.psc.core.identityaccess.internal.persistence.LoginRequestStore;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.ResponseCookie;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Keeps pending authorization requests in the database instead of the session. The session cookie
 * is {@code SameSite=Strict} and is not sent on the IdP's cross-site redirect back, so the request
 * is found by a hash of {@code state} and bound to the browser by the {@code __Host-psc-login}
 * cookie ({@code SameSite=Lax}, 10 minutes). The payload is encrypted and serialized as JSON (no
 * Java deserialization); rows are consumed on first use.
 */
@Component
class DatabaseLoginRequestRepository
    implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {

  static final String BINDING_COOKIE = "__Host-psc-login";
  private static final Duration TTL = Duration.ofMinutes(10);
  private static final String PURPOSE = "oauth-login-request";

  private final LoginRequestStore store;
  private final EnvelopeEncryptor encryptor;
  private final TransactionTemplate transactions;
  private final JsonMapper json;
  private final Clock clock;

  private final String cookieName;
  private final String listener;

  @org.springframework.beans.factory.annotation.Autowired
  DatabaseLoginRequestRepository(
      LoginRequestStore store,
      EnvelopeEncryptor encryptor,
      TransactionTemplate transactions,
      JsonMapper json,
      Clock clock) {
    this(store, encryptor, transactions, json, clock, BINDING_COOKIE, "customer");
  }

  /**
   * A repository with its own binding cookie and listener tag (the admin listener uses separate
   * ones; a login request is only usable on the listener that created it).
   */
  DatabaseLoginRequestRepository(
      LoginRequestStore store,
      EnvelopeEncryptor encryptor,
      TransactionTemplate transactions,
      JsonMapper json,
      Clock clock,
      String cookieName,
      String listener) {
    this.cookieName = cookieName;
    this.listener = listener;
    this.store = store;
    this.encryptor = encryptor;
    this.transactions = transactions;
    this.json = json;
    this.clock = clock;
  }

  @Override
  public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request) {
    return lookup(request, false).orElse(null);
  }

  @Override
  public void saveAuthorizationRequest(
      OAuth2AuthorizationRequest authorizationRequest,
      HttpServletRequest request,
      HttpServletResponse response) {
    if (authorizationRequest == null) {
      removeAuthorizationRequest(request, response);
      return;
    }
    String binding = Hashing.randomToken();
    byte[] payload =
        encryptor.encrypt(
            json.writeValueAsString(toMap(authorizationRequest)).getBytes(StandardCharsets.UTF_8),
            PURPOSE);
    transactions.executeWithoutResult(s ->
        store.insert(
            listener,
            Hashing.sha256(authorizationRequest.getState()),
            Hashing.sha256(binding),
            payload,
            clock.instant().plus(TTL)));
    response.addHeader("Set-Cookie", bindingCookie(binding, TTL).toString());
  }

  @Override
  public OAuth2AuthorizationRequest removeAuthorizationRequest(
      HttpServletRequest request, HttpServletResponse response) {
    Optional<OAuth2AuthorizationRequest> found = lookup(request, true);
    response.addHeader("Set-Cookie", bindingCookie("", Duration.ZERO).toString());
    return found.orElse(null);
  }

  private Optional<OAuth2AuthorizationRequest> lookup(HttpServletRequest request, boolean consume) {
    String state = request.getParameter(OAuth2ParameterNames.STATE);
    Optional<String> binding = bindingCookie(request);
    if (state == null || state.length() > 512 || binding.isEmpty()) {
      return Optional.empty();
    }
    String stateHash = Hashing.sha256(state);
    String bindingHash = Hashing.sha256(binding.get());
    Optional<byte[]> payload =
        transactions.execute(s ->
            consume
                ? store.take(listener, stateHash, bindingHash)
                : store.peek(listener, stateHash, bindingHash));
    if (payload == null || payload.isEmpty()) {
      return Optional.empty();
    }
    byte[] plain = encryptor.decrypt(payload.get(), PURPOSE);
    return Optional.of(fromMap(json.readValue(plain, new TypeReference<Map<String, Object>>() {})));
  }

  private Optional<String> bindingCookie(HttpServletRequest request) {
    Cookie[] cookies = request.getCookies();
    if (cookies == null) {
      return Optional.empty();
    }
    for (Cookie cookie : cookies) {
      if (cookieName.equals(cookie.getName()) && !cookie.getValue().isEmpty()) {
        return Optional.of(cookie.getValue());
      }
    }
    return Optional.empty();
  }

  private ResponseCookie bindingCookie(String value, Duration maxAge) {
    return ResponseCookie.from(cookieName, value)
        .httpOnly(true)
        .secure(true)
        .sameSite("Lax")
        .path("/")
        .maxAge(maxAge)
        .build();
  }

  private static Map<String, Object> toMap(OAuth2AuthorizationRequest r) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("authorizationUri", r.getAuthorizationUri());
    map.put("clientId", r.getClientId());
    map.put("redirectUri", r.getRedirectUri());
    map.put("scopes", List.copyOf(r.getScopes()));
    map.put("state", r.getState());
    map.put("additionalParameters", r.getAdditionalParameters());
    map.put("attributes", r.getAttributes());
    map.put("authorizationRequestUri", r.getAuthorizationRequestUri());
    return map;
  }

  @SuppressWarnings("unchecked")
  private static OAuth2AuthorizationRequest fromMap(Map<String, Object> map) {
    return OAuth2AuthorizationRequest.authorizationCode()
        .authorizationUri((String) map.get("authorizationUri"))
        .clientId((String) map.get("clientId"))
        .redirectUri((String) map.get("redirectUri"))
        .scopes(new LinkedHashSet<>((List<String>) map.get("scopes")))
        .state((String) map.get("state"))
        .additionalParameters((Map<String, Object>) map.get("additionalParameters"))
        .attributes((Map<String, Object>) map.get("attributes"))
        .authorizationRequestUri((String) map.get("authorizationRequestUri"))
        .build();
  }
}
