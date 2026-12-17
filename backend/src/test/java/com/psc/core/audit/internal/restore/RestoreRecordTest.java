package com.psc.core.audit.internal.restore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The restore record format as the verifier reads it (ADR-0017 amendment 2, increment A2b). */
class RestoreRecordTest {

  private static final String TENANT = "tenant:" + UUID.randomUUID();
  private static final String H = "a".repeat(64);

  private static String body(String chainId, String epoch, String nextXid, String lostCut) {
    return "{\"format\":\"psc-audit-restore-v1\",\"restoreId\":\"0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d\","
        + "\"epoch\":"
        + epoch
        + ",\"previousEpoch\":0,\"operator\":\"operator-1\",\"nextXid\":\""
        + nextXid
        + "\",\"tailHorizon\":\"900\",\"restorePoint\":\"2026-12-16T10:00:00Z\","
        + "\"restoreEventTime\":\"2026-12-16T10:05:00Z\",\"targetCluster\":\"test-x\","
        + "\"evidence\":{\"verified\":false},\"configuration\":{\"approverRegistrySha256\":\""
        + H
        + "\"},\"otherBodies\":[],\"superseded\":[],"
        + "\"unboundEpochKeys\":[],\"chains\":{\""
        + chainId
        + "\":{\"lastSurviving\":{\"batchNo\":1,\"key\":\"k\",\"chainedRoot\":\""
        + H
        + "\"},\"recovered\":[],\"lost\":[{\"key\":\"k2\",\"chainedRoot\":\""
        + H
        + "\",\"fromXid\":\"10\",\"toXid\":\"20\",\"cutAt\":"
        + lostCut
        + "}],\"tail\":{\"start\":\"20\",\"horizon\":\"900\",\"leafCount\":0,\"merkleRoot\":\""
        + H
        + "\",\"lastChainedRoot\":\""
        + H
        + "\"}}}}";
  }

  /** Parses the canonical form (as the procedure writes it) when the text is JSON at all. */
  private static RestoreRecord parse(String json) throws RestoreRecord.Invalid {
    String canonical;
    try {
      canonical =
          com.psc.pack.json.CanonicalJson.canonicalize(
              tools.jackson.databind.json.JsonMapper.builder().build().readTree(json));
    } catch (tools.jackson.core.JacksonException e) {
      canonical = json;
    }
    return RestoreRecord.parse(canonical.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void onlyTheCanonicalByteFormIsABody() throws Exception {
    String canonical =
        com.psc.pack.json.CanonicalJson.canonicalize(
            tools.jackson.databind.json.JsonMapper.builder()
                .build()
                .readTree(body(TENANT, "1", "900", "null")));
    assertThat(RestoreRecord.parse(canonical.getBytes(StandardCharsets.UTF_8)).epoch())
        .isEqualTo(1);
    // The same content with a space, or a duplicated key, is not a body the procedure wrote.
    assertThatThrownBy(
            () -> RestoreRecord.parse((" " + canonical).getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(RestoreRecord.Invalid.class);
    String duplicated = canonical.replaceFirst("\\{", "{\"epoch\":2,");
    assertThatThrownBy(() -> RestoreRecord.parse(duplicated.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(RestoreRecord.Invalid.class);
  }

  @Test
  void aWellFormedBodyParses() throws Exception {
    RestoreRecord r = parse(body(TENANT, "1", "900", "null"));
    assertThat(r.epoch()).isEqualTo(1);
    assertThat(r.nextXid()).isEqualTo(900);
    assertThat(r.chains().get(TENANT).lost())
        .singleElement()
        .satisfies(l -> assertThat(l.cutAtMicros()).isNull());
    assertThat(r.chains().get(TENANT).tail().horizon()).isEqualTo(900);
  }

  @Test
  void anythingOutsideTheFormatIsInvalid() {
    for (String bad :
        new String[] {
          "not json",
          "[]",
          body(TENANT, "1", "900", "null").replace("psc-audit-restore-v1", "v0"),
          body("tenant:not-a-uuid", "1", "900", "null"),
          body("../etc", "1", "900", "null"),
          body(TENANT, "0", "900", "null"),
          body(TENANT, "\"1\"", "900", "null"),
          body(TENANT, "1", "-5", "null"),
          body(TENANT, "1", "9".repeat(25), "null"),
          body(TENANT, "1", "900", "12"),
          body(TENANT, "1", "900", "null").replace("\"leafCount\":0", "\"leafCount\":\"0\""),
          body(TENANT, "1", "900", "null").replace("\"verified\":false", "\"verified\":\"no\""),
          body(TENANT, "1", "900", "null").replace(",\"otherBodies\":[]", ""),
          body(TENANT, "1", "901", "null"),
          body(TENANT, "1", "900", "null").replace("operator-1", "Operator 1"),
          body(TENANT, "1", "900", "null").replace("10:00:00Z", "10:00:00.000000001Z"),
          body(TENANT, "1", "900", "null")
              .replace("\"approverRegistrySha256\":\"" + H, "\"x\":\"" + H)
        }) {
      assertThatThrownBy(() -> parse(bad)).as(bad).isInstanceOf(RestoreRecord.Invalid.class);
    }
  }
}
