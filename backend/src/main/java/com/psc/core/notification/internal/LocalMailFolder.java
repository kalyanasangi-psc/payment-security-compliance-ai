package com.psc.core.notification.internal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/** Writes emails as text files to a folder instead of sending them ({@code make local}, tests). */
@Component
@Profile("local | test")
@ConditionalOnProperty("psc.notification.email.local-directory")
class LocalMailFolder implements MailSender {

  private final Path directory;

  LocalMailFolder(
      Environment environment,
      @Value("${psc.notification.email.local-directory}") String directory) {
    if (!environment.acceptsProfiles(Profiles.of("local | test"))) {
      throw new IllegalStateException("LocalMailFolder runs only with the local or test profile");
    }
    this.directory = Path.of(directory);
  }

  @Override
  public void send(Message message) throws IOException {
    Files.createDirectories(
        directory,
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    Path target = directory.resolve(UUID.fromString(message.id()) + ".txt");
    Path part = Files.createTempFile(directory, "part-", ".tmp"); // created 0600
    Files.writeString(
        part,
        "To: " + message.to() + "\nSubject: " + message.subject() + "\n\n" + message.body(),
        StandardCharsets.UTF_8);
    Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }
}
