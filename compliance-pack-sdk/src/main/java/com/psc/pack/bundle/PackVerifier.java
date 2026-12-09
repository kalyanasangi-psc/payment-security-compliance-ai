package com.psc.pack.bundle;

/** Verifies a bundle signature against trusted keys only. */
public interface PackVerifier {

  /** True when the signature is by a trusted key and covers exactly {@code bundleSha256}. */
  boolean verify(PackSignature signature, String bundleSha256);
}
