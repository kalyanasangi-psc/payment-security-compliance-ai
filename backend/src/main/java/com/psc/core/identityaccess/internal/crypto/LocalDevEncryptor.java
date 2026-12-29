package com.psc.core.identityaccess.internal.crypto;

import com.psc.core.shared.security.EnvelopeEncryptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * AES-256-GCM for local development and tests only. Without a key file the key is random and never
 * leaves memory, so what it encrypted cannot be read after a restart. {@code
 * psc.crypto.local-key-file} names a file with 32 bytes in Base64 that only its owner can read; the
 * local product keeps its chat with it. Starts only when the {@code local} or {@code test} profile
 * is active (allowlist).
 */
@Component
@ConditionalOnProperty(name = "psc.crypto.mode", havingValue = "local-dev")
class LocalDevEncryptor implements EnvelopeEncryptor {

  private static final int IV_BYTES = 12;
  private static final int TAG_BITS = 128;

  private final SecretKey key;
  private final SecureRandom random = new SecureRandom();

  LocalDevEncryptor(Environment environment) throws GeneralSecurityException, IOException {
    if (!environment.acceptsProfiles(Profiles.of("local | test"))) {
      throw new IllegalStateException("LocalDevEncryptor runs only with the local or test profile");
    }
    String file = environment.getProperty("psc.crypto.local-key-file", "");
    if (!file.isBlank()) {
      this.key = read(Path.of(file));
      return;
    }
    KeyGenerator generator = KeyGenerator.getInstance("AES");
    generator.init(256, random);
    this.key = generator.generateKey();
  }

  private static SecretKey read(Path file) throws IOException {
    if (!Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS).stream()
        .allMatch(p -> p.name().startsWith("OWNER_"))) {
      throw new IllegalStateException("The local key file must be readable by its owner only");
    }
    byte[] bytes = Base64.getDecoder().decode(Files.readString(file).strip());
    if (bytes.length != 32) {
      throw new IllegalStateException("The local key file must hold 32 bytes in Base64");
    }
    return new SecretKeySpec(bytes, "AES");
  }

  @Override
  public byte[] encrypt(byte[] plaintext, String purpose) {
    byte[] iv = new byte[IV_BYTES];
    random.nextBytes(iv);
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
      cipher.updateAAD(purpose.getBytes(StandardCharsets.UTF_8));
      byte[] sealed = cipher.doFinal(plaintext);
      return ByteBuffer.allocate(IV_BYTES + sealed.length).put(iv).put(sealed).array();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("encryption failed", e);
    }
  }

  @Override
  public byte[] decrypt(byte[] ciphertext, String purpose) {
    if (ciphertext.length <= IV_BYTES) {
      throw new IllegalArgumentException("ciphertext too short");
    }
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, ciphertext, 0, IV_BYTES));
      cipher.updateAAD(purpose.getBytes(StandardCharsets.UTF_8));
      return cipher.doFinal(ciphertext, IV_BYTES, ciphertext.length - IV_BYTES);
    } catch (GeneralSecurityException e) {
      throw new IllegalArgumentException("decryption failed", e);
    }
  }
}
