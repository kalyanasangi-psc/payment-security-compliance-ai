package com.psc.core.evidence.internal;

import com.psc.core.evidence.UploadTarget;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Local and test {@link UploadTarget}: returns the form a presigned S3 POST would have, for a URL
 * under the reserved {@code .invalid} domain. Nothing is uploaded anywhere. Exists only with the
 * {@code local} or {@code test} profile (allowlist); elsewhere there is no upload target until the
 * S3 presigner (1.5c), so Core refuses to start.
 */
@Component
@Profile("local | test")
class LocalUploadTarget implements UploadTarget {

  static final String URL = "https://quarantine.local.invalid/upload";

  LocalUploadTarget(Environment environment) {
    if (!environment.acceptsProfiles(Profiles.of("local | test"))) {
      throw new IllegalStateException("LocalUploadTarget runs only with the local or test profile");
    }
  }

  @Override
  public PresignedUpload presign(
      String objectKey, String contentType, long maxBytes, Duration ttl) {
    Instant expires = Instant.now().plus(ttl).truncatedTo(ChronoUnit.SECONDS);
    Map<String, String> fields = new LinkedHashMap<>();
    fields.put("key", objectKey);
    fields.put("Content-Type", contentType);
    // What the S3 policy would carry as content-length-range [1, maxBytes].
    fields.put("x-psc-content-length-range", "1," + maxBytes);
    return new PresignedUpload(URL, fields, expires);
  }
}
