package com.psc.core.identityaccess.internal.obo;

import com.psc.core.identityaccess.OboIssuer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Test-only access to the OBO signer: builds hostile or malformed tokens signed with the running
 * application's in-memory key (generated at start-up; nothing is committed).
 */
public final class OboTestTokens {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private OboTestTokens() {}

  /** The header and claims of a compact token, decoded without verification. */
  public static ObjectNode header(String token) {
    return (ObjectNode) JSON.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[0]));
  }

  public static ObjectNode claims(String token) {
    return (ObjectNode) JSON.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
  }

  /** Signs exactly this header and these claims with the application's OBO key. */
  public static String sign(OboIssuer issuer, ObjectNode header, ObjectNode claims) {
    return ((OboTokens) issuer).sign(header, claims);
  }

  /** Signs raw header and claims JSON (for duplicate keys and other parser cases). */
  public static String signRaw(OboIssuer issuer, String header, String claims) {
    return ((OboTokens) issuer)
        .signRaw(header.getBytes(StandardCharsets.UTF_8), claims.getBytes(StandardCharsets.UTF_8));
  }

  public static String keyId(OboIssuer issuer) {
    return ((OboTokens) issuer).keyId();
  }
}
