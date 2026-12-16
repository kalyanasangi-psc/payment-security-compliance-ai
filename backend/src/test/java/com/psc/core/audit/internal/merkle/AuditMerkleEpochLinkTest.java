package com.psc.core.audit.internal.merkle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** The epoch link of ADR-0017 amendment 2 point 15, recomputed independently. */
class AuditMerkleEpochLinkTest {

  @Test
  void theEpochLinkFollowsTheAmendment() throws Exception {
    String last = "11".repeat(32);
    String body = "22".repeat(32);
    String chain = "tenant:0f0e0d0c-0b0a-4908-8706-050403020100";
    MessageDigest d = MessageDigest.getInstance("SHA-256");
    d.update("psc-audit-epoch-v1".getBytes(StandardCharsets.UTF_8));
    d.update(HexFormat.of().parseHex(last));
    byte[] name = chain.getBytes(StandardCharsets.UTF_8);
    d.update(ByteBuffer.allocate(4).putInt(name.length).array());
    d.update(name);
    d.update(ByteBuffer.allocate(8).putLong(2).array());
    d.update(HexFormat.of().parseHex(body));
    assertThat(AuditMerkle.epochLink(last, chain, 2, body))
        .isEqualTo(HexFormat.of().formatHex(d.digest()));
    assertThat(AuditMerkle.epochLink(AuditMerkle.ZERO, chain, 2, body))
        .isNotEqualTo(AuditMerkle.epochLink(last, chain, 2, body));
    assertThat(AuditMerkle.epochLink(last, chain, 3, body))
        .isNotEqualTo(AuditMerkle.epochLink(last, chain, 2, body));
    assertThatThrownBy(() -> AuditMerkle.epochLink(last, chain, 0, body))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
