package com.psc.core.identityaccess.internal.obo;

import com.psc.core.identityaccess.OboCall;
import com.psc.pack.crypto.P256;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies an OBO token presented on the internal tool listener. Strict: bounded size, exactly
 * three base64url segments, exactly the expected header members ({@code alg=ES256}, {@code
 * typ=obo+jwt}, a known {@code kid}) and claims, no duplicate JSON keys, a P-256 signature by the
 * current key, {@code iss}, {@code aud}, a lifetime of at most 15 minutes, and {@code exp} and
 * {@code iat} within a small clock skew. Certificate binding and the thread header are checked by
 * the listener against the returned call. Every failure names a reason for the audit trail; the
 * caller sees one undifferentiated 401.
 */
@Component
public class OboValidator {

  /** Allowed clock skew for {@code exp} and {@code iat}. */
  static final Duration SKEW = Duration.ofSeconds(30);

  /** Outcome: a verified call or a refusal reason (an audit code, never token content). */
  public record Result(Optional<OboCall> call, String reason) {

    static Result ok(OboCall call) {
      return new Result(Optional.of(call), "ok");
    }

    static Result refused(String reason) {
      return new Result(Optional.empty(), reason);
    }
  }

  private static final Base64.Decoder B64 = Base64.getUrlDecoder();

  private final OboKeys keys;
  private final Clock clock;
  private final JsonMapper strict =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  OboValidator(OboKeys keys, Clock clock) {
    this.keys = keys;
    this.clock = clock;
  }

  /** Verifies a compact token. */
  public Result verify(String token) {
    if (token == null || token.length() > OboFormat.MAX_LENGTH) {
      return Result.refused("malformed");
    }
    if (!OboFormat.COMPACT.matcher(token).matches()) {
      return Result.refused("malformed");
    }
    String[] parts = token.split("\\.", -1);
    JsonNode header;
    JsonNode claims;
    byte[] signature;
    try {
      header = strict.readTree(B64.decode(parts[0]));
      claims = strict.readTree(B64.decode(parts[1]));
      signature = B64.decode(parts[2]);
    } catch (JacksonException | IllegalArgumentException e) {
      return Result.refused("malformed");
    }
    if (header == null || !header.isObject() || !keys(header).equals(OboFormat.HEADER)) {
      return Result.refused("bad_header");
    }
    if (!OboFormat.ALG.equals(text(header, "alg"))) {
      return Result.refused("bad_algorithm");
    }
    if (!OboFormat.TYP.equals(text(header, "typ"))) {
      return Result.refused("wrong_type");
    }
    String kid = text(header, "kid");
    Optional<PublicKey> key = kid == null ? Optional.empty() : keys.verificationKey(kid);
    if (key.isEmpty()) {
      return Result.refused("unknown_key");
    }
    byte[] input = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
    if (!P256.verify(key.get(), input, signature)) {
      return Result.refused("bad_signature");
    }
    if (claims == null || !claims.isObject() || !keys(claims).equals(OboFormat.CLAIMS)) {
      return Result.refused("bad_claims");
    }
    if (!OboFormat.ISSUER.equals(text(claims, "iss"))) {
      return Result.refused("wrong_issuer");
    }
    if (!OboFormat.AUDIENCE.equals(text(claims, "aud"))) {
      return Result.refused("wrong_audience");
    }
    try {
      return claims(claims);
    } catch (IllegalArgumentException e) {
      return Result.refused("bad_claims");
    }
  }

  private Result claims(JsonNode claims) {
    long iat = seconds(claims.get("iat"));
    long exp = seconds(claims.get("exp"));
    Instant now = clock.instant();
    if (exp <= iat || exp - iat > OboTokensLifetime.SECONDS) {
      return Result.refused("bad_lifetime");
    }
    if (!Instant.ofEpochSecond(exp).plus(SKEW).isAfter(now)) {
      return Result.refused("expired");
    }
    if (Instant.ofEpochSecond(iat).minus(SKEW).isAfter(now)) {
      return Result.refused("not_yet_valid");
    }
    JsonNode cnf = claims.get("cnf");
    if (cnf == null
        || !cnf.isObject()
        || !keys(cnf).equals(Set.of(OboFormat.CNF_THUMBPRINT))
        || !matches(text(cnf, OboFormat.CNF_THUMBPRINT), OboFormat.THUMBPRINT)) {
      return Result.refused("bad_claims");
    }
    long segment = seconds(claims.get("seg"));
    if (segment > OboFormat.MAX_SEGMENT) {
      return Result.refused("bad_claims");
    }
    String graph = text(claims, "graph");
    String jti = text(claims, "jti");
    if (!matches(graph, OboFormat.GRAPH) || !matches(jti, OboFormat.JTI)) {
      return Result.refused("bad_claims");
    }
    List<String> tools = strings(claims.get("tools"), OboFormat.MAX_TOOLS);
    for (String tool : tools) {
      if (!OboFormat.TOOL.matcher(tool).matches() || OboFormat.NEVER.contains(tool)) {
        return Result.refused("bad_claims");
      }
    }
    List<String> products = strings(claims.get("scope"), OboFormat.MAX_PRODUCTS);
    if (products.isEmpty()) {
      return Result.refused("bad_claims");
    }
    Set<UUID> scope = new HashSet<>();
    for (String product : products) {
      scope.add(uuid(product));
    }
    return Result.ok(
        new OboCall(
            uuid(text(claims, "tenant")),
            uuid(text(claims, "sub")),
            uuid(text(claims, "membership")),
            scope,
            uuid(text(claims, "assessmentVersionId")),
            uuid(text(claims, "threadId")),
            (int) segment,
            graph,
            tools,
            jti,
            Instant.ofEpochSecond(iat),
            Instant.ofEpochSecond(exp),
            text(cnf, OboFormat.CNF_THUMBPRINT)));
  }

  private static Set<String> keys(JsonNode object) {
    Set<String> names = new HashSet<>();
    object.propertyNames().forEach(names::add);
    return names;
  }

  private static String text(JsonNode object, String name) {
    JsonNode value = object.get(name);
    return value != null && value.isString() ? value.asString() : null;
  }

  private static boolean matches(String value, java.util.regex.Pattern pattern) {
    return value != null && pattern.matcher(value).matches();
  }

  /** A positive integral claim (NumericDate, segment number). */
  private static long seconds(JsonNode value) {
    if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
      throw new IllegalArgumentException("not a NumericDate");
    }
    long seconds = value.longValue();
    if (seconds <= 0) {
      throw new IllegalArgumentException("not a NumericDate");
    }
    return seconds;
  }

  private static List<String> strings(JsonNode value, int max) {
    if (value == null || !value.isArray() || value.size() > max) {
      throw new IllegalArgumentException("not a bounded string array");
    }
    List<String> result = new ArrayList<>();
    for (JsonNode item : value) {
      if (!item.isString()) {
        throw new IllegalArgumentException("not a string");
      }
      result.add(item.asString());
    }
    if (new HashSet<>(result).size() != result.size()) {
      throw new IllegalArgumentException("duplicate entries");
    }
    return result;
  }

  private static UUID uuid(String value) {
    if (value == null || value.length() != 36) {
      throw new IllegalArgumentException("not a UUID");
    }
    UUID id = UUID.fromString(value);
    if (!id.toString().equals(value)) {
      throw new IllegalArgumentException("not a canonical UUID");
    }
    return id;
  }

  /** The issuer's maximum lifetime in seconds. */
  private static final class OboTokensLifetime {
    static final long SECONDS = com.psc.core.identityaccess.OboIssuer.LIFETIME.toSeconds();
  }
}
