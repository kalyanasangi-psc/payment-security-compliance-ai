package com.psc.core.identityaccess.internal.obo;

import com.psc.pack.crypto.P256;
import java.util.Set;
import java.util.regex.Pattern;

/** The OBO token format (ADR-0018 rev 3, ADR-0028 §3, ADR-0018 amendments 1 and 3). */
final class OboFormat {

  static final String ALG = P256.ALGORITHM;
  static final String TYP = "obo+jwt";
  static final String ISSUER = "psc-core";
  static final String AUDIENCE = "psc-internal-tools";
  static final String CNF_THUMBPRINT = "x5t#S256";

  /** Exactly these header members; anything else (crit, jku, x5u, ...) is refused. */
  static final Set<String> HEADER = Set.of("alg", "typ", "kid");

  /** Exactly these claims. */
  static final Set<String> CLAIMS =
      Set.of(
          "iss",
          "aud",
          "sub",
          "tenant",
          "membership",
          "scope",
          "assessmentVersionId",
          "threadId",
          "seg",
          "graph",
          "tools",
          "iat",
          "exp",
          "jti",
          "cnf");

  /** Upper bound of a compact token (refused before decoding). */
  static final int MAX_LENGTH = 8192;

  static final int MAX_TOOLS = 64;
  static final int MAX_SEGMENT = 100_000;
  static final int MAX_PRODUCTS = 16;

  static final Pattern COMPACT =
      Pattern.compile("^[A-Za-z0-9_-]{2,1024}\\.[A-Za-z0-9_-]{2,6000}\\.[A-Za-z0-9_-]{86}$");
  static final Pattern TOOL = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");
  static final Pattern GRAPH = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");
  static final Pattern THUMBPRINT = Pattern.compile("^[A-Za-z0-9_-]{43}$");
  static final Pattern JTI = Pattern.compile("^[A-Za-z0-9-]{1,64}$");

  /** Tools that are never placed in a token (INTERNAL_TOOL_CONTRACTS §1, SR-11). */
  static final Set<String> NEVER = Set.of("submit_security_test", "cancel_security_test");

  private OboFormat() {}
}
