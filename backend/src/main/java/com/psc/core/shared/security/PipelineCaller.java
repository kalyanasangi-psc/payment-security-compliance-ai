package com.psc.core.shared.security;

/**
 * The verified caller of an internal pipeline operation (1.5c): its identity and the SHA-256
 * fingerprint of the client certificate it presented. Supplied to pipeline handlers from the TLS
 * session only, never from the request; recorded in the intake's audit events so every stage report
 * names the exact certificate that made it.
 */
public record PipelineCaller(PipelineIdentity identity, String certificateSha256) {

  public PipelineCaller {
    if (identity == null
        || certificateSha256 == null
        || !certificateSha256.matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException("a pipeline caller needs an identity and a fingerprint");
    }
  }
}
