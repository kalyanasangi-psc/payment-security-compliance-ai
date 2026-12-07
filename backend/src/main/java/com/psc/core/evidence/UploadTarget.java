package com.psc.core.evidence;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * Storage port for the quarantine upload (ADR-0010 stage 1): a presigned POST for one
 * server-generated key with a size limit. Phase 1 has only a local/test implementation that uploads
 * nothing; outside the local and test profiles there is no implementation until the S3 presigner
 * (1.5c), so Core does not start (fail closed).
 */
public interface UploadTarget {

  /** A presigned POST: the form fields the browser must send with the file. */
  record PresignedUpload(String url, Map<String, String> fields, Instant expiresAt) {

    public PresignedUpload {
      fields = Map.copyOf(fields);
    }
  }

  PresignedUpload presign(String objectKey, String contentType, long maxBytes, Duration ttl);
}
