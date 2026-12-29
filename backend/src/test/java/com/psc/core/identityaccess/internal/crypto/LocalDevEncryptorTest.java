package com.psc.core.identityaccess.internal.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

class LocalDevEncryptorTest {

  private static MockEnvironment profile(String... profiles) {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles(profiles);
    return environment;
  }

  @Test
  void refusesAnyProfileOutsideTheAllowlist() {
    assertThatThrownBy(() -> new LocalDevEncryptor(profile()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new LocalDevEncryptor(profile("staging")))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new LocalDevEncryptor(profile("cell-eu1")))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void roundTripsAndBindsPurpose() throws Exception {
    LocalDevEncryptor encryptor = new LocalDevEncryptor(profile("test"));
    byte[] sealed = encryptor.encrypt("secret".getBytes(StandardCharsets.UTF_8), "a");
    assertThat(new String(encryptor.decrypt(sealed, "a"), StandardCharsets.UTF_8))
        .isEqualTo("secret");
    assertThatThrownBy(() -> encryptor.decrypt(sealed, "b"))
        .isInstanceOf(IllegalArgumentException.class);
    sealed[sealed.length - 1] ^= 1;
    assertThatThrownBy(() -> encryptor.decrypt(sealed, "a"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void readsAKeyFileThatOnlyItsOwnerCanRead(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("chat.key");
    Files.writeString(file, Base64.getEncoder().encodeToString(new byte[32]) + "\n");
    MockEnvironment environment = profile("local");
    environment.setProperty("psc.crypto.local-key-file", file.toString());
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
    assertThatThrownBy(() -> new LocalDevEncryptor(environment))
        .isInstanceOf(IllegalStateException.class);
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    byte[] sealed =
        new LocalDevEncryptor(environment).encrypt("text".getBytes(StandardCharsets.UTF_8), "a");
    assertThat(new LocalDevEncryptor(environment).decrypt(sealed, "a"))
        .isEqualTo("text".getBytes(StandardCharsets.UTF_8));
    Files.writeString(file, Base64.getEncoder().encodeToString(new byte[16]));
    assertThatThrownBy(() -> new LocalDevEncryptor(environment))
        .isInstanceOf(IllegalStateException.class);
  }
}
