package com.psc.pack.bundle;

/** Signs bundle digests. Phase 1: local Ed25519 (dev only); KMS-backed signer in increment 1.7. */
public interface PackSigner {

  PackSignature sign(String bundleSha256);
}
