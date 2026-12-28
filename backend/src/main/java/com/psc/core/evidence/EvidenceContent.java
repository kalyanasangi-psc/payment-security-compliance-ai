package com.psc.core.evidence;

/**
 * Storage port for reading a cleaned evidence file (ADR-0010 amendment 18): the output of the DLP
 * stage, never an original. Like {@link UploadTarget} it has only a local implementation; the S3
 * one follows with the AWS go-live, and Core does not start without one.
 */
public interface EvidenceContent {

  /** The largest cleaned file that is shown. */
  int MAX_BYTES = 5 * 1024 * 1024;

  /** The file is not there, cannot be read or is larger than {@link #MAX_BYTES}. */
  class Unavailable extends Exception {
    private static final long serialVersionUID = 1L;

    public Unavailable(String message) {
      super(message);
    }
  }

  /** The bytes under the key; the caller compares their hash with the recorded one. */
  byte[] read(String objectKey) throws Unavailable;
}
