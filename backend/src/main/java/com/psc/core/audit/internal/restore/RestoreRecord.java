package com.psc.core.audit.internal.restore;

import com.psc.core.audit.internal.merkle.AnchorStore;
import com.psc.core.audit.internal.merkle.LocalAnchorStore;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A restore record body ({@code psc-audit-restore-v1}, ADR-0017 amendment 2 point 10) as the
 * restore procedure writes it and the verifier reads it, and the approval rule both apply. Keeping
 * them in one place means the procedure and the verifier cannot disagree (increment A2b).
 */
public final class RestoreRecord {

  public static final String FORMAT = "psc-audit-restore-v1";
  // Duplicate keys are refused: approvers and the verifier must read the same values (review A2b
  // L2).
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();
  private static final Pattern OPERATOR = Pattern.compile("^[a-z0-9-]{1,64}$");
  private static final Pattern APPROVAL =
      Pattern.compile(
          "^restores/"
              + LocalAnchorStore.UUID_RE
              + "/approvals/([a-z0-9-]{1,64})/([0-9a-f]{64})\\.sig$");
  private static final Pattern XID = Pattern.compile("^\\d{1,19}$");
  private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");

  /** The body did not parse or does not follow the format. */
  public static final class Invalid extends Exception {
    private static final long serialVersionUID = 1L;

    public Invalid(String message) {
      super(message);
    }
  }

  /** The last batch of the previous epoch that survived the restore. */
  public record Surviving(long batchNo, String key, String chainedRoot) {}

  /** A batch recovered by {@code restoreId} (this restore or an abandoned attempt). */
  public record Recovered(long batchNo, UUID restoreId) {}

  /** A batch lost in the restore; {@code cutAtMicros} is null in epoch 0. */
  public record Lost(String key, String chainedRoot, long fromXid, long toXid, Long cutAtMicros) {}

  /** The tail commitment {@code [start, horizon)}. */
  public record Tail(
      long start, long horizon, long leafCount, String merkleRoot, String lastChainedRoot) {}

  /** One chain's part of the record. */
  public record ChainPart(
      Surviving lastSurviving, List<Recovered> recovered, List<Lost> lost, Tail tail) {}

  /** Another restore body, listed with its hash (abandoned or superseded). */
  public record OtherBody(String key, String sha256, Long approvedEpoch) {}

  private final UUID restoreId;
  private final long epoch;
  private final long previousEpoch;
  private final String operator;
  private final long nextXid;
  private final long tailHorizon;
  private final Instant restorePoint;
  private final Instant restoreEventTime;
  private final String targetCluster;
  private final boolean evidenceVerified;
  private final String approverRegistrySha256;
  private final TreeMap<String, ChainPart> chains;
  private final List<OtherBody> otherBodies;
  private final TreeSet<Long> superseded;

  private RestoreRecord(JsonNode d) throws Invalid {
    if (!FORMAT.equals(text(d, "format"))) {
      throw new Invalid("unknown format");
    }
    restoreId = uuid(text(d, "restoreId"));
    epoch = whole(d, "epoch");
    previousEpoch = whole(d, "previousEpoch");
    if (epoch < 1 || epoch > 9999 || previousEpoch < 0 || previousEpoch >= epoch) {
      throw new Invalid("invalid epoch numbers");
    }
    operator = text(d, "operator");
    if (!OPERATOR.matcher(operator).matches()) {
      throw new Invalid("invalid operator id");
    }
    nextXid = xid(text(d, "nextXid"));
    tailHorizon = xid(text(d, "tailHorizon"));
    if (nextXid != tailHorizon) {
      throw new Invalid("X0 and H differ");
    }
    restorePoint = instant(text(d, "restorePoint"));
    restoreEventTime = instant(text(d, "restoreEventTime"));
    targetCluster = text(d, "targetCluster");
    JsonNode evidence = d.path("evidence");
    if (!evidence.path("verified").isBoolean()) {
      throw new Invalid("evidence.verified missing");
    }
    evidenceVerified = evidence.path("verified").asBoolean();
    approverRegistrySha256 = hex(text(object(d, "configuration"), "approverRegistrySha256"));
    chains = new TreeMap<>();
    JsonNode chainsNode = object(d, "chains");
    for (var entry : chainsNode.properties()) {
      if (!entry.getKey().matches("^(platform|tenant:" + LocalAnchorStore.UUID_RE + ")$")) {
        throw new Invalid("invalid chain id");
      }
      chains.put(entry.getKey(), chain(entry.getValue()));
    }
    otherBodies = new ArrayList<>();
    for (JsonNode o : array(d, "otherBodies")) {
      JsonNode approved = o.path("approvedEpoch");
      otherBodies.add(
          new OtherBody(
              text(o, "key"),
              hex(text(o, "sha256")),
              approved.isNull() || approved.isMissingNode() ? null : whole(o, "approvedEpoch")));
    }
    superseded = new TreeSet<>();
    for (JsonNode n : array(d, "superseded")) {
      if (!n.canConvertToLong() || !n.isIntegralNumber()) {
        throw new Invalid("invalid superseded epoch");
      }
      superseded.add(n.asLong());
    }
    array(d, "unboundEpochKeys");
  }

  /** Parses a body; {@link Invalid} for anything that does not follow the format. */
  public static RestoreRecord parse(byte[] body) throws Invalid {
    JsonNode doc;
    try {
      doc = JSON.readTree(body);
    } catch (JacksonException e) {
      throw new Invalid("not JSON");
    }
    if (doc == null || !doc.isObject()) {
      throw new Invalid("not an object");
    }
    // The procedure writes canonical JSON: any other byte form is not a body it wrote.
    if (!java.util.Arrays.equals(
        com.psc.pack.json.CanonicalJson.canonicalize(doc)
            .getBytes(java.nio.charset.StandardCharsets.UTF_8),
        body)) {
      throw new Invalid("not canonical");
    }
    return new RestoreRecord(doc);
  }

  private static ChainPart chain(JsonNode c) throws Invalid {
    if (!c.isObject()) {
      throw new Invalid("chain entry is not an object");
    }
    Surviving surviving = null;
    JsonNode s = c.path("lastSurviving");
    if (s.isObject()) {
      surviving = new Surviving(whole(s, "batchNo"), text(s, "key"), hex(text(s, "chainedRoot")));
    } else if (!s.isNull()) {
      throw new Invalid("lastSurviving missing");
    }
    List<Recovered> recovered = new ArrayList<>();
    for (JsonNode r : array(c, "recovered")) {
      recovered.add(new Recovered(whole(r, "batchNo"), uuid(text(r, "restoreId"))));
    }
    List<Lost> lost = new ArrayList<>();
    for (JsonNode l : array(c, "lost")) {
      JsonNode cut = l.path("cutAt");
      lost.add(
          new Lost(
              text(l, "key"),
              hex(text(l, "chainedRoot")),
              xid(text(l, "fromXid")),
              xid(text(l, "toXid")),
              cut.isNull() || cut.isMissingNode() ? null : xid(text(l, "cutAt"))));
    }
    Tail tail = null;
    JsonNode t = c.path("tail");
    if (t.isObject()) {
      tail =
          new Tail(
              xid(text(t, "start")),
              xid(text(t, "horizon")),
              whole(t, "leafCount"),
              hex(text(t, "merkleRoot")),
              hex(text(t, "lastChainedRoot")));
    } else if (!t.isNull()) {
      throw new Invalid("tail missing");
    }
    return new ChainPart(surviving, List.copyOf(recovered), List.copyOf(lost), tail);
  }

  private static String text(JsonNode n, String field) throws Invalid {
    JsonNode v = n.path(field);
    if (!v.isString()) {
      throw new Invalid(field + " missing");
    }
    return v.asString();
  }

  private static long whole(JsonNode n, String field) throws Invalid {
    JsonNode v = n.path(field);
    if (!v.isIntegralNumber() || !v.canConvertToLong()) {
      throw new Invalid(field + " is not a whole number");
    }
    return v.asLong();
  }

  private static JsonNode object(JsonNode n, String field) throws Invalid {
    JsonNode v = n.path(field);
    if (!v.isObject()) {
      throw new Invalid(field + " missing");
    }
    return v;
  }

  private static JsonNode array(JsonNode n, String field) throws Invalid {
    JsonNode v = n.path(field);
    if (!v.isArray()) {
      throw new Invalid(field + " missing");
    }
    return v;
  }

  private static long xid(String value) throws Invalid {
    if (!XID.matcher(value).matches()) {
      throw new Invalid("invalid number");
    }
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException e) {
      throw new Invalid("invalid number");
    }
  }

  private static String hex(String value) throws Invalid {
    if (!HEX64.matcher(value).matches()) {
      throw new Invalid("invalid hash");
    }
    return value;
  }

  private static UUID uuid(String value) throws Invalid {
    if (!value.matches("^" + LocalAnchorStore.UUID_RE + "$")) {
      throw new Invalid("invalid uuid");
    }
    return UUID.fromString(value);
  }

  private static Instant instant(String value) throws Invalid {
    try {
      Instant t = Instant.parse(value);
      // Microseconds, as timestamptz stores them, so the epoch-row comparison is exact (L4).
      if (t.getNano() % 1000 != 0) {
        throw new Invalid("sub-microsecond time");
      }
      return t;
    } catch (DateTimeParseException e) {
      throw new Invalid("invalid time");
    }
  }

  public UUID restoreId() {
    return restoreId;
  }

  public long epoch() {
    return epoch;
  }

  public long previousEpoch() {
    return previousEpoch;
  }

  public String operator() {
    return operator;
  }

  public long nextXid() {
    return nextXid;
  }

  public long tailHorizon() {
    return tailHorizon;
  }

  public Instant restorePoint() {
    return restorePoint;
  }

  public Instant restoreEventTime() {
    return restoreEventTime;
  }

  public String targetCluster() {
    return targetCluster;
  }

  public boolean evidenceVerified() {
    return evidenceVerified;
  }

  public String approverRegistrySha256() {
    return approverRegistrySha256;
  }

  public java.util.SortedMap<String, ChainPart> chains() {
    return java.util.Collections.unmodifiableSortedMap(chains);
  }

  public List<OtherBody> otherBodies() {
    return List.copyOf(otherBodies);
  }

  public java.util.SortedSet<Long> superseded() {
    return java.util.Collections.unmodifiableSortedSet(superseded);
  }

  // ---------- Lost anchors ----------

  /**
   * Whether a lost batch's anchor document continues the chain from the batch before it ({@code
   * prevTo}, {@code prevRoot}): its own key fields, its xid range and its chained root recomputed
   * from its fields. An anchor planted in the next slot that does not chain from the real head is
   * never a lost batch (review A2b M3). The procedure and the verifier both apply this.
   */
  public static boolean continues(
      JsonNode doc, String chain, long epoch, long batchNo, long prevTo, String prevRoot) {
    if (doc == null || !doc.isObject()) {
      return false;
    }
    try {
      JsonNode epochField = doc.path("epoch");
      boolean epochOk =
          epoch == 0
              ? epochField.isMissingNode()
              : epochField.isIntegralNumber() && epochField.asLong() == epoch;
      if (!epochOk
          || !chain.equals(doc.path("chain").asString(""))
          || !doc.path("batchNo").isIntegralNumber()
          || doc.path("batchNo").asLong() != batchNo
          || !doc.path("leafCount").isIntegralNumber()
          || !doc.path("prevChainedRoot").asString("").equals(prevRoot)) {
        return false;
      }
      long from = xid(text(doc, "fromXid"));
      long to = xid(text(doc, "toXid"));
      String merkle = hex(text(doc, "merkleRoot"));
      int leafCount = Math.toIntExact(doc.path("leafCount").asLong());
      if (from != prevTo || to <= from || leafCount < 0) {
        return false;
      }
      String chained =
          com.psc.core.audit.internal.merkle.AuditMerkle.chained(
              prevRoot, chain, batchNo, from, to, leafCount, merkle);
      return chained.equals(doc.path("chainedRoot").asString(""));
    } catch (Invalid | ArithmeticException | IllegalArgumentException e) {
      return false;
    }
  }

  // ---------- Hashing and approvals ----------

  /** Hex SHA-256 of raw bytes (record bodies are hashed as stored). */
  public static String sha256Hex(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Registry approvers with a valid signature over the approval message, never {@code excluded}
   * (the body's operator), counted by distinct public key. Each signature lives at {@code
   * approvals/<approver>/<sha256 of the signature>.sig}, so a bad one never blocks its approver.
   */
  public static List<String> approvers(
      AnchorStore anchors, ApproverRegistry registry, UUID restore, String bodySha, String excluded)
      throws IOException {
    TreeMap<String, String> valid = new TreeMap<>();
    String prefix = "restores/" + restore + "/approvals/";
    for (String key : anchors.keys()) {
      if (!key.startsWith(prefix)) {
        continue;
      }
      Matcher m = APPROVAL.matcher(key);
      if (!m.matches() || m.group(1).equals(excluded)) {
        continue;
      }
      Optional<byte[]> sig = anchors.get(key);
      if (sig.isPresent()
          && sha256Hex(sig.get()).equals(m.group(2))
          && registry.verifies(m.group(1), restore, bodySha, sig.get())) {
        registry
            .key(m.group(1))
            .ifPresent(
                k -> valid.putIfAbsent(HexFormat.of().formatHex(k.getEncoded()), m.group(1)));
      }
    }
    return new ArrayList<>(new TreeSet<>(valid.values()));
  }
}
