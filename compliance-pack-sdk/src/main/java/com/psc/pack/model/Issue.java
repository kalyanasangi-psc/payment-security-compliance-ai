package com.psc.pack.model;

/**
 * A validation, lint or test finding.
 *
 * @param code stable machine-readable code, for example {@code SCHEMA} or {@code
 *     UNKNOWN_REQUIREMENT}
 * @param file pack-relative file path, or {@code ""} for pack-level issues
 * @param location JSON location inside the file (instance path), or {@code ""}
 * @param message human-readable explanation (never contains pack normative text)
 */
public record Issue(String code, String file, String location, String message) {

  public static Issue of(String code, String file, String message) {
    return new Issue(code, file, "", message);
  }
}
