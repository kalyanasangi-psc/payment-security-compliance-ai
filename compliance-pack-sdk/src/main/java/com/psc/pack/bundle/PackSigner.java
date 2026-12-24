package com.psc.pack.bundle;

/**
 * Signs bundle digests. Phase 1: a local P-256 key (dev only); KMS-backed signer in increment 1.7.
 */
public interface PackSigner {

  PackSignature sign(String bundleSha256);
}
