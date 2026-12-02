package com.psc.core.support;

import com.psc.pack.json.CanonicalJson;
import com.webauthn4j.converter.util.ObjectConverter;
import com.webauthn4j.data.AttestationConveyancePreference;
import com.webauthn4j.data.AuthenticatorAssertionResponse;
import com.webauthn4j.data.AuthenticatorAttestationResponse;
import com.webauthn4j.data.AuthenticatorSelectionCriteria;
import com.webauthn4j.data.PublicKeyCredential;
import com.webauthn4j.data.PublicKeyCredentialCreationOptions;
import com.webauthn4j.data.PublicKeyCredentialDescriptor;
import com.webauthn4j.data.PublicKeyCredentialParameters;
import com.webauthn4j.data.PublicKeyCredentialRequestOptions;
import com.webauthn4j.data.PublicKeyCredentialRpEntity;
import com.webauthn4j.data.PublicKeyCredentialType;
import com.webauthn4j.data.PublicKeyCredentialUserEntity;
import com.webauthn4j.data.ResidentKeyRequirement;
import com.webauthn4j.data.UserVerificationRequirement;
import com.webauthn4j.data.attestation.authenticator.AAGUID;
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier;
import com.webauthn4j.data.client.Origin;
import com.webauthn4j.data.client.challenge.DefaultChallenge;
import com.webauthn4j.data.extension.client.AuthenticationExtensionClientOutput;
import com.webauthn4j.data.extension.client.RegistrationExtensionClientOutput;
import com.webauthn4j.test.authenticator.webauthn.NoneAttestationAuthenticator;
import com.webauthn4j.test.authenticator.webauthn.WebAuthnAuthenticatorAdaptor;
import com.webauthn4j.test.client.ClientPlatform;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Emulated WebAuthn authenticator (webauthn4j-test) driving the step-up API like a browser would.
 * Synthetic keys only.
 */
public final class Passkey {

  public static final String RP_ID = "localhost";
  public static final String ORIGIN = "https://localhost";

  /** The admin portal's origin (its own allowlist, review 1.3c L6). */
  public static final String ADMIN_ORIGIN = "https://admin.localhost";

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
  private static final Base64.Decoder D64 = Base64.getUrlDecoder();

  private final NoneAttestationAuthenticator authenticator;
  private final ClientPlatform platform;
  private final UserVerificationRequirement userVerification;

  public Passkey() {
    this(true);
  }

  /** Paths for tenant users (default) or for platform operators on the admin listener. */
  private String registrationOptionsPath = "/api/v1/me/webauthn/registration-options";

  private String credentialsPath = "/api/v1/me/webauthn/credentials";
  private String challengesPath = "/api/v1/step-up/challenges";
  private String registerAction = "registerWebAuthnCredential";
  private String registerResourceType = "webauthn_credential";

  /** A passkey for a platform operator (admin listener endpoints, ADR-0034). */
  public static Passkey operator() {
    Passkey key = new Passkey();
    key.registrationOptionsPath = "/api/v1/admin/me/webauthn/registration-options";
    key.credentialsPath = "/api/v1/admin/me/webauthn/credentials";
    key.challengesPath = "/api/v1/admin/me/step-up-challenges";
    key.registerAction = "adminRegisterWebAuthnCredential";
    key.registerResourceType = "operator_webauthn_credential";
    key.setOrigin(ADMIN_ORIGIN);
    return key;
  }

  /** {@code userVerification}: whether the authenticator can verify the user (PIN/biometric). */
  private boolean clearUserVerifiedFlag;

  /**
   * Makes the next registration claim "user not verified" by clearing the UV bit in the attestation
   * object's authenticator data (unsigned with attestation {@code none}), as a hostile client
   * could. The emulator itself always sets UV.
   */
  public Passkey withoutUserVerificationFlag() {
    clearUserVerifiedFlag = true;
    return this;
  }

  public Passkey(boolean userVerification) {
    this(userVerification, true);
  }

  /** A passkey that reports no signature counter (always 0), as many synced passkeys do. */
  public static Passkey withoutCounter() {
    return new Passkey(true, false);
  }

  private Passkey(boolean userVerification, boolean counter) {
    authenticator =
        new NoneAttestationAuthenticator(
            new AAGUID(UUID.randomUUID()),
            counter ? 1 : 0,
            userVerification,
            new ObjectConverter());
    authenticator.setCountUpEnabled(counter);
    // A UV-incapable authenticator is asked with "discouraged" so the server, not the emulator,
    // must reject the missing user verification.
    this.userVerification =
        userVerification
            ? UserVerificationRequirement.REQUIRED
            : UserVerificationRequirement.DISCOURAGED;
    platform =
        new ClientPlatform(Origin.create(ORIGIN), new WebAuthnAuthenticatorAdaptor(authenticator));
  }

  public void setOrigin(String origin) {
    platform.setOrigin(Origin.create(origin));
  }

  public static JsonMapper json() {
    return JSON;
  }

  /** Registration without step-up (first key or after recovery). */
  public HttpResponse<String> register(Browser browser) {
    return register(browser, null);
  }

  /**
   * Requests options, creates a credential and completes registration. When {@code stepUpKey} is
   * given, that (already registered) key approves the registration with step-up.
   */
  public HttpResponse<String> register(Browser browser, Passkey stepUpKey) {
    HttpResponse<String> optionsResponse = browser.post(registrationOptionsPath, "{}", Map.of());
    if (optionsResponse.statusCode() != 201) {
      return optionsResponse;
    }
    JsonNode options = JSON.readTree(optionsResponse.body());
    String registrationId = options.path("registrationId").asString();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("registrationId", registrationId);
    body.put("label", "test key");
    body.put("credential", create(options.path("publicKey")));
    String bodyJson = JSON.writeValueAsString(body);
    Map<String, String> headers = new LinkedHashMap<>();
    if (stepUpKey != null) {
      headers.put(
          "X-Step-Up-Assertion",
          stepUpKey.approve(
              browser, registerAction, registerResourceType, registrationId, bodyJson));
    }
    return browser.post(credentialsPath, bodyJson, headers);
  }

  /** Gets registration options and builds the completion body without sending it. */
  public String prepareRegistration(Browser browser) {
    HttpResponse<String> optionsResponse = browser.post(registrationOptionsPath, "{}", Map.of());
    if (optionsResponse.statusCode() != 201) {
      throw new IllegalStateException("options refused: " + optionsResponse.body());
    }
    JsonNode options = JSON.readTree(optionsResponse.body());
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("registrationId", options.path("registrationId").asString());
    body.put("label", "test key");
    body.put("credential", create(options.path("publicKey")));
    return JSON.writeValueAsString(body);
  }

  /** Registers and fails the test if it does not succeed. */
  public Passkey enrol(Browser browser) {
    HttpResponse<String> response = register(browser);
    if (response.statusCode() != 201) {
      throw new IllegalStateException(
          "enrolment failed: " + response.statusCode() + " " + response.body());
    }
    return this;
  }

  /** Requests a challenge for the binding and returns the X-Step-Up-Assertion header value. */
  public String approve(
      Browser browser, String action, String resourceType, String resourceId, String bodyJson) {
    if (!challengesPath.equals("/api/v1/step-up/challenges")) {
      HttpResponse<String> response =
          browser.post(
              challengesPath,
              JSON.writeValueAsString(
                  Map.of(
                      "action", action,
                      "resourceType", resourceType,
                      "resourceId", resourceId,
                      "resourceDigest", digest(action, resourceType, resourceId, bodyJson))),
              Map.of());
      if (response.statusCode() != 201) {
        throw new IllegalStateException(
            "challenge failed: " + response.statusCode() + " " + response.body());
      }
      return sign(JSON.readTree(response.body()));
    }
    return sign(challenge(browser, action, resourceType, resourceId, bodyJson));
  }

  /** Requests a step-up challenge; returns the response body (fails on non-201). */
  public static JsonNode challenge(
      Browser browser, String action, String resourceType, String resourceId, String bodyJson) {
    HttpResponse<String> response =
        challengeResponse(browser, action, resourceType, resourceId, bodyJson);
    if (response.statusCode() != 201) {
      throw new IllegalStateException(
          "challenge failed: " + response.statusCode() + " " + response.body());
    }
    return JSON.readTree(response.body());
  }

  public static HttpResponse<String> challengeResponse(
      Browser browser, String action, String resourceType, String resourceId, String bodyJson) {
    String request =
        JSON.writeValueAsString(
            Map.of(
                "action",
                action,
                "resourceType",
                resourceType,
                "resourceId",
                resourceId,
                "resourceDigest",
                digest(action, resourceType, resourceId, bodyJson)));
    return browser.post("/api/v1/step-up/challenges", request, Map.of());
  }

  /** Client-side digest (ADR-0032 §4) of the body the client is about to send. */
  public static String digest(
      String action, String resourceType, String resourceId, String bodyJson) {
    Map<String, Object> value = new LinkedHashMap<>();
    value.put("action", action);
    value.put("resourceType", resourceType);
    value.put("resourceId", resourceId);
    value.put("body", JSON.readTree(bodyJson == null ? "{}" : bodyJson));
    return CanonicalJson.sha256Hex(JSON, value);
  }

  /** Signs a challenge response with this authenticator; returns the header value. */
  public String sign(JsonNode challengeResponse) {
    return sign(challengeResponse, true);
  }

  /**
   * Signs ignoring the server's allow-list (as a hostile client could), using this authenticator's
   * own discoverable credential.
   */
  public String signIgnoringAllowList(JsonNode challengeResponse) {
    return sign(challengeResponse, false);
  }

  /** Signs as if called from a cross-origin iframe (clientData.crossOrigin = true). */
  public String signCrossOrigin(JsonNode challengeResponse) {
    crossOrigin = true;
    try {
      return sign(challengeResponse, true);
    } finally {
      crossOrigin = false;
    }
  }

  private boolean crossOrigin;

  private String sign(JsonNode challengeResponse, boolean honourAllowList) {
    JsonNode options = challengeResponse.path("publicKeyOptions");
    List<PublicKeyCredentialDescriptor> allow = new ArrayList<>();
    for (JsonNode c : honourAllowList ? options.path("allowCredentials") : JSON.createArrayNode()) {
      allow.add(
          new PublicKeyCredentialDescriptor(
              PublicKeyCredentialType.PUBLIC_KEY, D64.decode(c.path("id").asString()), null));
    }
    PublicKeyCredentialRequestOptions request =
        new PublicKeyCredentialRequestOptions(
            new DefaultChallenge(D64.decode(options.path("challenge").asString())),
            120_000L,
            options.path("rpId").asString(),
            allow,
            userVerification,
            null);
    PublicKeyCredential<AuthenticatorAssertionResponse, AuthenticationExtensionClientOutput>
        credential =
            crossOrigin
                ? platform.get(
                    request,
                    new com.webauthn4j.data.client.CollectedClientData(
                        com.webauthn4j.data.client.ClientDataType.WEBAUTHN_GET,
                        request.getChallenge(),
                        platform.getOrigin(),
                        Boolean.TRUE,
                        null))
                : platform.get(request);
    Map<String, Object> response = new LinkedHashMap<>();
    response.put(
        "clientDataJSON", B64.encodeToString(credential.getResponse().getClientDataJSON()));
    response.put(
        "authenticatorData", B64.encodeToString(credential.getResponse().getAuthenticatorData()));
    response.put("signature", B64.encodeToString(credential.getResponse().getSignature()));
    if (credential.getResponse().getUserHandle() != null) {
      response.put("userHandle", B64.encodeToString(credential.getResponse().getUserHandle()));
    }
    Map<String, Object> json = new LinkedHashMap<>();
    json.put("id", B64.encodeToString(credential.getRawId()));
    json.put("rawId", B64.encodeToString(credential.getRawId()));
    json.put("type", "public-key");
    json.put("response", response);
    json.put("clientExtensionResults", Map.of());
    return B64.encodeToString(JSON.writeValueAsString(json).getBytes(StandardCharsets.UTF_8));
  }

  private Map<String, Object> create(JsonNode publicKey) {
    JsonNode user = publicKey.path("user");
    PublicKeyCredentialCreationOptions options =
        new PublicKeyCredentialCreationOptions(
            new PublicKeyCredentialRpEntity(
                publicKey.path("rp").path("id").asString(),
                publicKey.path("rp").path("name").asString()),
            new PublicKeyCredentialUserEntity(
                D64.decode(user.path("id").asString()),
                user.path("name").asString(),
                user.path("displayName").asString()),
            new DefaultChallenge(D64.decode(publicKey.path("challenge").asString())),
            List.of(
                new PublicKeyCredentialParameters(
                    PublicKeyCredentialType.PUBLIC_KEY, COSEAlgorithmIdentifier.ES256)),
            120_000L,
            List.of(),
            new AuthenticatorSelectionCriteria(
                null, ResidentKeyRequirement.REQUIRED, userVerification),
            AttestationConveyancePreference.NONE,
            null);
    PublicKeyCredential<AuthenticatorAttestationResponse, RegistrationExtensionClientOutput>
        credential = platform.create(options);
    Map<String, Object> response = new LinkedHashMap<>();
    response.put(
        "clientDataJSON", B64.encodeToString(credential.getResponse().getClientDataJSON()));
    byte[] attestationObject = credential.getResponse().getAttestationObject();
    if (clearUserVerifiedFlag) {
      attestationObject = clearUv(attestationObject);
    }
    response.put("attestationObject", B64.encodeToString(attestationObject));
    response.put("transports", List.of());
    Map<String, Object> json = new LinkedHashMap<>();
    json.put("id", B64.encodeToString(credential.getRawId()));
    json.put("rawId", B64.encodeToString(credential.getRawId()));
    json.put("type", "public-key");
    json.put("response", response);
    json.put("clientExtensionResults", Map.of());
    return json;
  }

  /**
   * Clears the UV bit (0x04) of the flags byte that follows SHA-256(rpId) in authenticator data.
   */
  private static byte[] clearUv(byte[] attestationObject) {
    byte[] rpIdHash;
    try {
      rpIdHash =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(RP_ID.getBytes(StandardCharsets.UTF_8));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
    for (int i = 0; i + rpIdHash.length < attestationObject.length; i++) {
      if (java.util.Arrays.equals(
          attestationObject, i, i + rpIdHash.length, rpIdHash, 0, rpIdHash.length)) {
        byte[] copy = attestationObject.clone();
        copy[i + rpIdHash.length] = (byte) (copy[i + rpIdHash.length] & ~0x04);
        return copy;
      }
    }
    throw new IllegalStateException("authenticator data not found");
  }
}
