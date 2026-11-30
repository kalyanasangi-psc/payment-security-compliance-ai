package com.psc.core.identityaccess.internal.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * AES-256-GCM with a random key generated at start-up, for local development and tests only. The
 * key never leaves memory, so sessions do not survive a restart. Starts only when the {@code local}
 * or {@code test} profile is active (allowlist).
 */
@Component
@ConditionalOnProperty(name = "psc.crypto.mode", havingValue = "local-dev")
class LocalDevEncryptor implements EnvelopeEncryptor {

  private static final int IV_BYTES = 12;
  private static final int TAG_BITS = 128;

  private final SecretKey key;
  private final SecureRandom random = new SecureRandom();

  LocalDevEncryptor(Environment environment) throws GeneralSecurityException {
    if (!environment.acceptsProfiles(Profiles.of("local | test"))) {
      throw new IllegalStateException("LocalDevEncryptor runs only with the local or test profile");
    }
    KeyGenerator generator = KeyGenerator.getInstance("AES");
    generator.init(256, random);
    this.key = generator.generateKey();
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
