package com.psc.core.identityaccess.internal.obo;

import com.psc.core.identityaccess.OboIssuer;
import com.psc.core.identityaccess.OboToken;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Mints OBO tokens: compact JWS, {@code alg=EdDSA} (Ed25519 via the JDK), {@code typ=obo+jwt},
 * {@code kid}; claims {@code iss=psc-core}, {@code aud=psc-internal-tools}, principal, tenant,
 * membership, product scope, assessment version, thread, run segment ({@code seg}), graph, tools,
 * {@code iat}, {@code exp} (at most 15 minutes and never beyond the run segment), {@code jti} and
 * {@code cnf.x5t#S256}.
 */
@Component
class OboTokens implements OboIssuer {

  private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

  private final OboKeys keys;
  private final Clock clock;
  private final JsonMapper json = JsonMapper.builder().build();

  OboTokens(OboKeys keys, Clock clock) {
    this.keys = keys;
    this.clock = clock;
  }

  @Override
  public OboToken mint(Grant grant) {
    Instant now = clock.instant();
    long iat = now.getEpochSecond();
    long exp = Math.min(now.plus(LIFETIME).getEpochSecond(), grant.notAfter().getEpochSecond());
    if (exp <= iat) {
      throw new IllegalArgumentException("the run segment has ended");
    }
    if (grant.productScope().isEmpty() || grant.productScope().size() > OboFormat.MAX_PRODUCTS) {
      throw new IllegalArgumentException("a token covers 1 to 16 products");
    }
    if (grant.tools().size() > OboFormat.MAX_TOOLS) {
      throw new IllegalArgumentException("too many tools");
    }
    for (String tool : grant.tools()) {
      if (!OboFormat.TOOL.matcher(tool).matches() || OboFormat.NEVER.contains(tool)) {
        throw new IllegalArgumentException("tool not allowed in a token: " + tool);
      }
    }
    if (grant.segment() < 1 || grant.segment() > OboFormat.MAX_SEGMENT) {
      throw new IllegalArgumentException("invalid segment");
    }
    if (!OboFormat.GRAPH.matcher(grant.graph()).matches()) {
      throw new IllegalArgumentException("invalid graph");
    }
    if (!OboFormat.THUMBPRINT.matcher(grant.certificateThumbprint()).matches()) {
      throw new IllegalArgumentException("invalid certificate thumbprint");
    }
    String jti = UUID.randomUUID().toString();
    ObjectNode claims = json.createObjectNode();
    claims.put("iss", OboFormat.ISSUER);
    claims.put("aud", OboFormat.AUDIENCE);
    claims.put("sub", grant.userId().toString());
    claims.put("tenant", grant.tenantId().toString());
    claims.put("membership", grant.membershipId().toString());
    ArrayNode scope = claims.putArray("scope");
    grant.productScope().stream().map(UUID::toString).sorted().forEach(scope::add);
    claims.put("assessmentVersionId", grant.assessmentVersionId().toString());
    claims.put("threadId", grant.threadId().toString());
    claims.put("seg", grant.segment());
    claims.put("graph", grant.graph());
    ArrayNode tools = claims.putArray("tools");
    grant.tools().stream().distinct().sorted().forEach(tools::add);
    claims.put("iat", iat);
    claims.put("exp", exp);
    claims.put("jti", jti);
    claims.putObject("cnf").put(OboFormat.CNF_THUMBPRINT, grant.certificateThumbprint());
    return new OboToken(sign(header(keys.keyId()), claims), jti, Instant.ofEpochSecond(exp));
  }

  ObjectNode header(String kid) {
    ObjectNode header = json.createObjectNode();
    header.put("alg", OboFormat.ALG);
    header.put("typ", OboFormat.TYP);
    header.put("kid", kid);
    return header;
  }

  /**
   * Signs exactly the given header and claims with the OBO key. Package-private: tests use it to
   * build malformed or hostile tokens; production code mints only through {@link #mint}.
   */
  String sign(ObjectNode header, ObjectNode claims) {
    return signRaw(
        json.writeValueAsString(header).getBytes(StandardCharsets.UTF_8),
        json.writeValueAsString(claims).getBytes(StandardCharsets.UTF_8));
  }

  /** Signs raw header and payload bytes (for duplicate-key and other parser tests). */
  String signRaw(byte[] header, byte[] payload) {
    String input = B64.encodeToString(header) + "." + B64.encodeToString(payload);
    return input + "." + B64.encodeToString(keys.sign(input.getBytes(StandardCharsets.US_ASCII)));
  }

  String keyId() {
    return keys.keyId();
  }
}
