package com.psc.core.evidence.internal;

import com.psc.core.evidence.UploadTarget;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Local and test {@link UploadTarget}. With {@code psc.evidence.local-upload.url} and {@code
 * .key-file} it signs a form for the receiver of {@code make local} ({@code
 * psc_evidence.pipeline.local_service}); without them the form names a host under the reserved
 * {@code .invalid} domain and nothing is uploaded anywhere. Exists only with the {@code local} or
 * {@code test} profile (allowlist); elsewhere there is no upload target until the S3 presigner, so
 * Core refuses to start.
 */
@Component
@Profile("local | test")
class LocalUploadTarget implements UploadTarget {

  static final String URL = "https://quarantine.local.invalid/upload";
  private static final Set<String> THIS_MACHINE = Set.of("localhost", "127.0.0.1");
  private static final int KEY_BYTES = 32;

  private final String url;
  private final SecretKeySpec key;

  LocalUploadTarget(
      Environment environment,
      @Value("${psc.evidence.local-upload.url:}") String url,
      @Value("${psc.evidence.local-upload.key-file:}") String keyFile) {
    if (!environment.acceptsProfiles(Profiles.of("local | test"))) {
      throw new IllegalStateException("LocalUploadTarget runs only with the local or test profile");
    }
    if (url.isBlank() != keyFile.isBlank()) {
      throw new IllegalStateException("psc.evidence.local-upload needs both url and key-file");
    }
    if (url.isBlank()) {
      this.url = URL;
      this.key = null;
      return;
    }
    if (!THIS_MACHINE.contains(String.valueOf(URI.create(url).getHost()))) {
      throw new IllegalStateException("psc.evidence.local-upload.url must be on this machine");
    }
    this.url = url;
    this.key = new SecretKeySpec(readKey(Path.of(keyFile)), "HmacSHA256");
  }

  private static byte[] readKey(Path file) {
    try {
      byte[] bytes = HexFormat.of().parseHex(Files.readString(file).strip());
      if (bytes.length == KEY_BYTES) {
        return bytes;
      }
    } catch (IOException | IllegalArgumentException e) {
      throw new IllegalStateException("psc.evidence.local-upload.key-file cannot be read", e);
    }
    throw new IllegalStateException("psc.evidence.local-upload.key-file must hold 32 bytes");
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
    if (key != null) {
      String until = Long.toString(expires.getEpochSecond());
      fields.put("x-psc-expires", until);
      fields.put("x-psc-signature", sign(objectKey, contentType, "1," + maxBytes, until));
    }
    return new PresignedUpload(url, fields, expires);
  }

  /** Over every field, one per line; none can contain a line break (validated by the API). */
  private String sign(String... values) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(key);
      String text = "psc-local-upload-v1\n" + String.join("\n", values);
      return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
