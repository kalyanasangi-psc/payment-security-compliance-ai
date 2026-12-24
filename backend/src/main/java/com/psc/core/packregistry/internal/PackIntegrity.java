package com.psc.core.packregistry.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.packregistry.internal.persistence.PackIntegrityQueries;
import com.psc.core.packregistry.internal.persistence.PackIntegrityQueries.StoredVersion;
import com.psc.core.shared.web.ApiException;
import com.psc.pack.bundle.Bundle;
import com.psc.pack.bundle.PackSignature;
import com.psc.pack.bundle.PackSignatures;
import com.psc.pack.bundle.PackVerifier;
import com.psc.pack.crypto.P256;
import com.psc.pack.json.CanonicalJson;
import com.psc.pack.json.Json;
import com.psc.pack.validate.PackContent;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Re-verifies a stored pack version before it is used (ADR-0033 amendment 2, review 1.3c M6
 * follow-up): the stored files must rebuild the canonical bundle with the recorded digest, the
 * recorded signature must verify for that digest with a currently trusted key, and the version,
 * requirement, testing-procedure and rule rows must be exactly what the files derive ({@link
 * PackRows}). A database credential that can write pack tables therefore cannot bring unsigned or
 * altered content into use. A version that fails is never served; a key removed from the trust
 * store makes the versions it signed unusable (revocation).
 *
 * <p>Versions are immutable, so a success is cached per version, digest and trust-store content.
 * The trust store is re-read at most once a minute.
 */
@Component
class PackIntegrity {

  static final String FAILED = "PACK_INTEGRITY_FAILED";

  private static final Logger LOG = LoggerFactory.getLogger(PackIntegrity.class);
  private static final Duration TRUST_REFRESH = Duration.ofMinutes(1);

  private record Trust(String digest, PackVerifier verifier, Instant loadedAt) {}

  private final PackIntegrityQueries queries;
  private final AuditLog audit;
  private final String trustedKeys;
  private final Clock clock;
  private final Map<String, Boolean> verified = new ConcurrentHashMap<>();
  private final Set<UUID> reported = ConcurrentHashMap.newKeySet();
  // Failures are re-checked at most once per trust refresh, and logged once per key (review N1).
  private final Map<String, Instant> failed = new ConcurrentHashMap<>();
  private volatile Trust trust;

  @Autowired
  PackIntegrity(
      PackIntegrityQueries queries,
      AuditLog audit,
      Environment environment,
      @Value("${psc.packs.trusted-keys:}") String trustedKeys) {
    this(queries, audit, trustedKeys, Clock.systemUTC());
    if (!environment.acceptsProfiles(Profiles.of("local | test"))) {
      // Without trusted keys no pack can be used; refuse to start rather than fail every request.
      if (trustedKeys.isBlank()) {
        throw new IllegalStateException(
            "psc.packs.trusted-keys is required outside the local and test profiles");
      }
      try {
        trust();
      } catch (ApiException e) {
        throw new IllegalStateException(
            "psc.packs.trusted-keys is not a readable file of P-256 keys", e);
      }
    }
  }

  PackIntegrity(PackIntegrityQueries queries, AuditLog audit, String trustedKeys, Clock clock) {
    this.queries = queries;
    this.audit = audit;
    this.trustedKeys = trustedKeys;
    this.clock = clock;
  }

  /** Throws {@code PACK_INTEGRITY_FAILED} unless the version verifies. */
  void require(UUID versionId) {
    if (!verifies(versionId)) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          FAILED,
          "The pack version failed its integrity check and is not used");
    }
  }

  /**
   * True when the version verifies or does not exist, so it is not a permission to use content:
   * only {@link PackCatalogueService#pinned} calls it, after looking the version up, to flag a
   * version for display. A failure is logged and audited exactly as by {@link #require}. An
   * unreadable trust store still throws (503).
   */
  boolean verifies(UUID versionId) {
    Trust current = trust();
    StoredVersion stored = queries.version(versionId).orElse(null);
    if (stored == null) {
      return true; // Nothing is served for a version that does not exist.
    }
    String key = versionId + "|" + stored.bundleSha256() + "|" + current.digest();
    if (verified.containsKey(key)) {
      return true;
    }
    Instant now = clock.instant();
    Instant lastFailure = failed.get(key);
    if (lastFailure != null && now.isBefore(lastFailure.plus(TRUST_REFRESH))) {
      return false;
    }
    String problem;
    try {
      problem = problem(versionId, stored, current.verifier());
    } catch (IllegalArgumentException | IllegalStateException | JacksonException e) {
      // Any stored value that cannot be read or canonicalised fails closed, with the alert (L7).
      problem = "stored rows cannot be read or canonicalised";
    }
    if (problem == null) {
      failed.remove(key);
      verified.put(key, Boolean.TRUE);
      return true;
    }
    if (failed.put(key, now) != null) {
      return false; // Already alerted for this version, digest and trust store.
    }
    LOG.error(
        "SECURITY: pack version {} ({}@{}) failed verification: {}",
        versionId,
        stored.packId(),
        stored.packVersion(),
        problem);
    if (reported.add(versionId)) {
      audit.recordPlatform(
          "packIntegrityFailed",
          AuditOutcome.FAILURE,
          Map.of(
              "packVersionId", versionId.toString(),
              "packId", stored.packId(),
              "packVersion", stored.packVersion(),
              "reason", problem));
    }
    return false;
  }

  /** The first mismatch, or null when the stored version is what its signed files say. */
  private String problem(UUID versionId, StoredVersion stored, PackVerifier verifier) {
    Map<String, JsonNode> files = new TreeMap<>();
    List<PackIntegrityQueries.StoredArtefact> artefacts = queries.artefacts(versionId);
    try {
      for (PackIntegrityQueries.StoredArtefact a : artefacts) {
        files.put(a.path(), Json.parse(a.content().getBytes(StandardCharsets.UTF_8)));
      }
    } catch (JacksonException | IllegalArgumentException e) {
      return "stored files are not JSON";
    }
    if (files.isEmpty()) {
      return "no stored files";
    }
    PackContent pack;
    String digest;
    try {
      pack = new PackContent(files);
      digest = Bundle.sha256Hex(Bundle.build(pack));
    } catch (IllegalArgumentException e) {
      return "stored files do not form a bundle";
    }
    if (!MessageDigest.isEqual(
        digest.getBytes(StandardCharsets.US_ASCII),
        stored.bundleSha256().getBytes(StandardCharsets.US_ASCII))) {
      return "stored files do not match the recorded digest";
    }
    PackSignature signature =
        new PackSignature(stored.signingKeyId(), P256.ALGORITHM, digest, stored.signature());
    if (!verifier.verify(signature, digest)) {
      return "signature is not valid for a trusted key";
    }
    PackRows rows;
    try {
      rows = PackRows.derive(pack);
    } catch (IllegalArgumentException | JacksonException e) {
      return "stored files cannot be read as a pack";
    }
    PackRows.Version v = rows.version();
    if (!v.packId().equals(stored.packId())
        || !v.packVersion().equals(stored.packVersion())
        || !v.standardVersion().equals(stored.standardVersion())
        || !v.platformApi().equals(stored.platformApi())
        || !v.rulesRuntime().equals(stored.rulesRuntime())
        || !v.manifest().equals(canonical(stored.manifest()))) {
      return "version row differs from the signed manifest";
    }
    List<String> expectedArtefacts =
        sorted(rows.artefacts(), a -> a.path() + "\u0000" + a.kind() + "\u0000" + a.content());
    List<String> storedArtefacts =
        sorted(artefacts, a -> a.path() + "\u0000" + a.kind() + "\u0000" + canonical(a.content()));
    if (!expectedArtefacts.equals(storedArtefacts)) {
      return "artefact kinds differ from the signed manifest";
    }
    if (!sorted(rows.requirements(), PackIntegrity::row)
        .equals(sorted(queries.requirements(versionId), PackIntegrity::row))) {
      return "requirement rows differ from the signed catalogue";
    }
    if (!sorted(
            rows.procedures(),
            p -> p.procedureId() + "|" + p.requirementId() + "|" + p.procedureTypes())
        .equals(
            sorted(
                queries.procedures(versionId),
                p -> p.procedureId() + "|" + p.requirementId() + "|" + p.types()))) {
      return "testing procedure rows differ from the signed catalogue";
    }
    if (!sorted(
            rows.rules(),
            r ->
                String.join(
                    "\u0000",
                    r.ruleId(),
                    r.ruleVersion(),
                    r.ruleType(),
                    r.requirementIds().toString(),
                    r.rulesRuntime(),
                    r.definition()))
        .equals(
            sorted(
                queries.rules(versionId),
                r ->
                    String.join(
                        "\u0000",
                        r.ruleId(),
                        r.ruleVersion(),
                        r.ruleType(),
                        r.requirementIds().toString(),
                        r.rulesRuntime(),
                        canonical(r.definition()))))) {
      return "rule rows differ from the signed rules";
    }
    return null;
  }

  private static String row(PackRows.Requirement r) {
    return String.join(
        "\u0000",
        r.requirementId(),
        String.valueOf(r.parentId()),
        String.valueOf(r.level()),
        r.shortTitle(),
        String.valueOf(r.critical()),
        String.valueOf(r.assessable()),
        String.valueOf(r.ordinal()));
  }

  private static String row(PackIntegrityQueries.StoredRequirement r) {
    return String.join(
        "\u0000",
        r.requirementId(),
        String.valueOf(r.parentId()),
        String.valueOf(r.level()),
        r.shortTitle(),
        String.valueOf(r.critical()),
        String.valueOf(r.assessable()),
        String.valueOf(r.ordinal()));
  }

  private static <T> List<String> sorted(List<T> items, Function<T, String> key) {
    List<String> keys = new ArrayList<>();
    items.forEach(i -> keys.add(key.apply(i)));
    keys.sort(Comparator.naturalOrder());
    return keys;
  }

  private static String canonical(String json) {
    return CanonicalJson.canonicalize(Json.parse(json.getBytes(StandardCharsets.UTF_8)));
  }

  /** The trust store, re-read at most once per {@link #TRUST_REFRESH}; fails closed. */
  private Trust trust() {
    Trust current = trust;
    Instant now = clock.instant();
    if (current != null && now.isBefore(current.loadedAt().plus(TRUST_REFRESH))) {
      return current;
    }
    try {
      if (trustedKeys.isBlank()) {
        throw new IOException("no trusted keys configured");
      }
      byte[] bytes = Files.readAllBytes(Path.of(trustedKeys));
      Map<String, PublicKey> keys = PackSignatures.trustedKeys(bytes);
      if (keys.isEmpty()) {
        // Valid: the last key was revoked. Every version fails its check; Core keeps running.
        LOG.error("SECURITY: no pack signing key is trusted");
      }
      Trust loaded = new Trust(Bundle.sha256Hex(bytes), PackSignatures.verifier(keys), now);
      trust = loaded;
      return loaded;
    } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
      LOG.error("SECURITY: pack trust store cannot be read: {}", e.getMessage());
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE, FAILED, "Pack versions cannot be verified at present");
    }
  }
}
