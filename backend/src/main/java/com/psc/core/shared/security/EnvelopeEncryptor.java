package com.psc.core.shared.security;

/**
 * Encrypts what is kept server-side but never searched (IdP tokens, pending login requests, chat
 * texts). The production implementation uses AWS KMS data keys (increment 1.7, ADR-0030); without
 * an implementation the application does not start.
 */
public interface EnvelopeEncryptor {

  /** Encrypts {@code plaintext}; {@code purpose} is bound as associated data. */
  byte[] encrypt(byte[] plaintext, String purpose);

  /** Decrypts; throws {@link IllegalArgumentException} when the data or purpose do not match. */
  byte[] decrypt(byte[] ciphertext, String purpose);
}
