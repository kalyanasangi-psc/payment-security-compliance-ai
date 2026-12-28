package com.psc.core.evidence.internal;

import com.psc.core.evidence.EvidenceContent;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Local and test {@link EvidenceContent}: the folder of cleaned files of {@code make local} ({@code
 * psc.evidence.local-content.directory}). The folders of originals are beside it and cannot be
 * named. Without the setting no file can be read.
 */
@Component
@Profile("local | test")
class LocalEvidenceContent implements EvidenceContent {

  /** {@code <tenant>/<upload>/<name>}; no segment starts with a dot. */
  private static final Pattern KEY =
      Pattern.compile("[a-f0-9-]{36}/[a-f0-9-]{36}/[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}");

  private final String directory;

  LocalEvidenceContent(
      Environment environment,
      @Value("${psc.evidence.local-content.directory:}") String directory) {
    if (!environment.acceptsProfiles(Profiles.of("local | test"))) {
      throw new IllegalStateException(
          "LocalEvidenceContent runs only with the local or test profile");
    }
    this.directory = directory;
  }

  @Override
  public byte[] read(String objectKey) throws Unavailable {
    if (directory.isBlank() || !KEY.matcher(objectKey).matches()) {
      throw new Unavailable("no such file");
    }
    try {
      Path root = Path.of(directory).toRealPath();
      Path file = root.resolve(objectKey);
      // A link in place of the file or of one of its folders would lead out of the folder.
      if (!file.getParent().toRealPath().equals(file.getParent())) {
        throw new Unavailable("no such file");
      }
      try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
        byte[] bytes = in.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) {
          throw new Unavailable("too large");
        }
        return bytes;
      }
    } catch (IOException e) {
      throw new Unavailable("cannot be read");
    }
  }
}
