package com.psc.core.identityaccess.internal.crypto;

/**
 * Encrypts small secrets kept server-side (IdP tokens, pending login requests). The production
 * implementation uses AWS KMS data keys (increment 1.7, ADR-0030); without an implementation the
 * application does not start.
 */
public interface EnvelopeEncryptor {

  /** Encrypts {@code plaintext}; {@code purpose} is bound as associated data. */
  byte[] encrypt(byte[] plaintext, String purpose);

  /** Decrypts; throws {@link IllegalArgumentException} when the data or purpose do not match. */
  byte[] decrypt(byte[] ciphertext, String purpose);
}
