package com.psc.core.audit.internal.merkle;

import com.psc.core.audit.internal.persistence.AuditBatchStore.Batch;
import com.psc.pack.json.CanonicalJson;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/**
 * The anchor content of a batch: canonical JSON of its fields, deterministic. Epoch-0 documents are
 * exactly the amendment 1 form (no timestamps); from epoch 1 they also carry {@code epoch} and the
 * server-set {@code cutAt} in epoch microseconds (ADR-0017 amendment 2 point 1).
 */
public final class AnchorDocument {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private AnchorDocument() {}

  public static byte[] of(Batch b) {
    Map<String, Object> doc = new LinkedHashMap<>();
    doc.put("algorithm", b.algorithm());
    doc.put("chain", b.chain());
    doc.put("batchNo", b.batchNo());
    doc.put("fromXid", Long.toString(b.fromXid()));
    doc.put("toXid", Long.toString(b.toXid()));
    doc.put("leafCount", b.leafCount());
    doc.put("merkleRoot", b.merkleRoot());
    doc.put("prevChainedRoot", b.prevChainedRoot());
    doc.put("chainedRoot", b.chainedRoot());
    if (b.epoch() != 0) {
      if (b.cutAtMicros() == null) {
        throw new IllegalStateException("a batch after epoch 0 must carry its cut time");
      }
      doc.put("epoch", b.epoch());
      doc.put("cutAt", Long.toString(b.cutAtMicros()));
    }
    return CanonicalJson.canonicalize(JSON.valueToTree(doc)).getBytes(StandardCharsets.UTF_8);
  }
}
