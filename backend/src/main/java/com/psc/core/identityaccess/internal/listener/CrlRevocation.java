package com.psc.core.identityaccess.internal.listener;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.security.cert.X509CRLEntry;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Revocation check for the internal mutual-TLS listeners (increment 1.7 L4): a CRL file issued by
 * the listener's CA, checked on every request (so resumed TLS sessions are covered too).
 *
 * <p>Fail-closed. A CRL is refused when its signature does not verify against the CA key or uses an
 * algorithm outside {@link #SIGNATURE_ALGORITHMS}; when its issuer is not the CA; when it carries
 * any critical extension at CRL or entry level, or an entry names another certificate issuer
 * (delta, partitioned and indirect CRLs are not supported); when it has no CRL number or next
 * update or is not yet valid; when it would go backwards (a lower CRL number, an equal number with
 * other content, or an older this-update than the CRL already accepted); or when it is already
 * unusable.
 *
 * <p>A refused update keeps the last good CRL. The last good CRL becomes unusable once it is past
 * its next update plus the grace, or older (this-update) than the maximum age; then every
 * certificate is refused as {@code revocation_status_unknown}, which the listeners answer with 503
 * so clients retry. The maximum age also bounds how long an older CRL put back before a restart
 * could hide a revocation (rollback protection does not survive a restart).
 *
 * <p>The file is re-read when its attributes change and in any case every {@link #FULL_RELOAD},
 * compared by SHA-256, at most once per {@link #RECHECK}. Only one request thread refreshes at a
 * time; the others keep using the last good CRL. How the file gets there (a sidecar or job copying
 * the CA's published CRL) is a deployment concern. In production the CA is AWS Private CA in
 * general-purpose mode publishing a complete CRL (ADR-0018 amendment 2).
 */
final class CrlRevocation {

  static final String REVOKED = "certificate_revoked";
  static final String UNKNOWN = "revocation_status_unknown";
  static final Duration RECHECK = Duration.ofSeconds(30);
  static final Duration FULL_RELOAD = Duration.ofMinutes(5);
  static final long MAX_BYTES = 10L * 1024 * 1024;
  static final Duration MAX_GRACE = Duration.ofHours(24);
  static final Duration MIN_MAX_AGE = Duration.ofHours(1);
  static final Duration MAX_MAX_AGE = Duration.ofDays(7);
  static final Set<String> SIGNATURE_ALGORITHMS =
      Set.of(
          "SHA256withECDSA",
          "SHA384withECDSA",
          "SHA512withECDSA",
          "SHA256withRSA",
          "SHA384withRSA",
          "SHA512withRSA",
          "RSASSA-PSS",
          "Ed25519");
  private static final Duration CLOCK_SKEW = Duration.ofMinutes(5);
  private static final String CRL_NUMBER = "2.5.29.20";
  private static final int CRL_SIGN = 6;

  private static final Logger LOG = LoggerFactory.getLogger(CrlRevocation.class);

  private record Accepted(
      X509CRL crl, BigInteger number, byte[] sha256, Instant thisUpdate, Instant nextUpdate) {}

  private record Seen(Object key, long modified, long size) {}

  private record Read(byte[] bytes, byte[] sha256, Seen seen) {}

  private final Path file;
  private final X509Certificate ca;
  private final Duration grace;
  private final Duration maxAge;
  private final Clock clock;
  private final String label;
  private final ReentrantLock refreshing = new ReentrantLock();
  private volatile Accepted current;
  private volatile Instant checkedAt;
  private volatile boolean unusableReported;
  private volatile boolean graceReported;
  // Guarded by refreshing.
  private Seen seen;
  private Instant fullAt;
  private byte[] refusedSha256;

  /** Loads and validates the CRL; refuses start-up when it is missing, invalid or unusable. */
  CrlRevocation(
      Path file, X509Certificate ca, Duration grace, Duration maxAge, Clock clock, String label) {
    if (grace.isNegative() || grace.compareTo(MAX_GRACE) > 0) {
      throw new IllegalStateException(label + " CRL grace must be between 0 and " + MAX_GRACE);
    }
    if (maxAge.compareTo(MIN_MAX_AGE) < 0 || maxAge.compareTo(MAX_MAX_AGE) > 0) {
      throw new IllegalStateException(
          label + " CRL maximum age must be between " + MIN_MAX_AGE + " and " + MAX_MAX_AGE);
    }
    boolean[] usage = ca.getKeyUsage();
    if (usage == null || usage.length <= CRL_SIGN || !usage[CRL_SIGN]) {
      throw new IllegalStateException(
          "the "
              + label
              + " CA certificate lacks the cRLSign key usage, so its CRLs cannot be used");
    }
    this.file = file;
    this.ca = ca;
    this.grace = grace;
    this.maxAge = maxAge;
    this.clock = clock;
    this.label = label;
    Instant now = clock.instant();
    try {
      Read read = read();
      this.current = check(read.bytes(), read.sha256(), null, now);
      this.seen = read.seen();
    } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
      throw new IllegalStateException("cannot use the " + label + " CRL " + file, e);
    }
    this.checkedAt = now;
    this.fullAt = now;
  }

  /** Why the certificate must be refused, if it must: revoked, or revocation status unknown. */
  Optional<String> problem(X509Certificate leaf) {
    Instant now = clock.instant();
    if (!now.isBefore(checkedAt.plus(RECHECK)) && refreshing.tryLock()) {
      try {
        checkedAt = now;
        refresh(now);
      } finally {
        refreshing.unlock();
      }
    }
    Accepted crl = current;
    if (unusable(crl, now)) {
      if (!unusableReported) {
        unusableReported = true;
        LOG.warn(
            "The {} CRL (number {}, next update {}) is no longer usable: every client certificate"
                + " is refused until a fresh CRL arrives",
            label,
            crl.number(),
            crl.nextUpdate());
      }
      return Optional.of(UNKNOWN);
    }
    if (unusableReported) {
      unusableReported = false;
      LOG.info("The {} CRL is usable again (number {})", label, crl.number());
    }
    if (now.isAfter(crl.nextUpdate()) && !graceReported) {
      graceReported = true;
      LOG.warn(
          "The {} CRL is past its next update {}; it is used for the grace of {} only",
          label,
          crl.nextUpdate(),
          grace);
    }
    return crl.crl().isRevoked(leaf) ? Optional.of(REVOKED) : Optional.empty();
  }

  private boolean unusable(Accepted crl, Instant now) {
    return now.isAfter(crl.nextUpdate().plus(grace)) || now.isAfter(crl.thisUpdate().plus(maxAge));
  }

  private void refresh(Instant now) {
    byte[] candidate = null;
    try {
      Seen attributes = attributes();
      boolean full = !now.isBefore(fullAt.plus(FULL_RELOAD));
      if (attributes.equals(seen) && !full) {
        return;
      }
      fullAt = now;
      Read read = read();
      seen = read.seen();
      candidate = read.sha256();
      if (Arrays.equals(candidate, current.sha256()) || Arrays.equals(candidate, refusedSha256)) {
        return;
      }
      current = check(read.bytes(), candidate, current, now);
      refusedSha256 = null;
      graceReported = false;
      LOG.info("Accepted a new {} CRL (number {})", label, current.number());
    } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
      // Remember a refused file so it is neither re-parsed nor re-logged until it changes.
      refusedSha256 = candidate;
      LOG.warn(
          "Kept the last good {} CRL (number {}): the file was refused: {}",
          label,
          current.number(),
          e.getMessage());
    }
  }

  private Seen attributes() throws IOException {
    BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
    return new Seen(
        attributes.fileKey(), attributes.lastModifiedTime().toMillis(), attributes.size());
  }

  /** Reads at most {@link #MAX_BYTES} from one open channel (no size check/read race). */
  private Read read() throws IOException, GeneralSecurityException {
    Seen attributes = attributes();
    try (SeekableByteChannel channel = Files.newByteChannel(file)) {
      if (channel.size() > MAX_BYTES) {
        throw new IllegalArgumentException("the CRL file is larger than " + MAX_BYTES + " bytes");
      }
      ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(channel.size() + 1, MAX_BYTES + 1));
      while (channel.read(buffer) > 0) {
        if (!buffer.hasRemaining()) {
          if (buffer.capacity() > MAX_BYTES) {
            throw new IllegalArgumentException(
                "the CRL file is larger than " + MAX_BYTES + " bytes");
          }
          buffer =
              ByteBuffer.allocate((int) Math.min(buffer.capacity() * 2L, MAX_BYTES + 1))
                  .put(buffer.flip());
        }
      }
      byte[] bytes = Arrays.copyOf(buffer.array(), buffer.position());
      return new Read(bytes, MessageDigest.getInstance("SHA-256").digest(bytes), attributes);
    }
  }

  private Accepted check(byte[] bytes, byte[] sha256, Accepted previous, Instant now)
      throws IOException, GeneralSecurityException {
    X509CRL crl;
    try (InputStream in = new ByteArrayInputStream(bytes)) {
      crl = (X509CRL) CertificateFactory.getInstance("X.509").generateCRL(in);
    }
    if (!crl.getIssuerX500Principal().equals(ca.getSubjectX500Principal())) {
      throw new IllegalArgumentException("the CRL issuer is not the listener's CA");
    }
    if (!SIGNATURE_ALGORITHMS.contains(crl.getSigAlgName())) {
      throw new IllegalArgumentException(
          "CRL signature algorithm " + crl.getSigAlgName() + " is not allowed");
    }
    crl.verify(ca.getPublicKey());
    Set<String> critical = crl.getCriticalExtensionOIDs();
    if (critical != null && !critical.isEmpty()) {
      throw new IllegalArgumentException("unsupported critical CRL extensions " + critical);
    }
    Set<? extends X509CRLEntry> entries = crl.getRevokedCertificates();
    if (entries != null) {
      for (X509CRLEntry entry : entries) {
        Set<String> entryCritical = entry.getCriticalExtensionOIDs();
        if ((entryCritical != null && !entryCritical.isEmpty())
            || entry.getCertificateIssuer() != null) {
          throw new IllegalArgumentException(
              "unsupported CRL entry (critical extension or other certificate issuer)");
        }
      }
    }
    if (crl.getNextUpdate() == null) {
      throw new IllegalArgumentException("the CRL has no next update");
    }
    Instant thisUpdate = crl.getThisUpdate().toInstant();
    if (thisUpdate.isAfter(now.plus(CLOCK_SKEW))) {
      throw new IllegalArgumentException("the CRL is not yet valid");
    }
    BigInteger number = crlNumber(crl);
    Accepted candidate =
        new Accepted(crl, number, sha256, thisUpdate, crl.getNextUpdate().toInstant());
    if (unusable(candidate, now)) {
      throw new IllegalArgumentException(
          "the CRL is past its next update plus grace, or older than the maximum age");
    }
    if (previous != null) {
      int order = number.compareTo(previous.number());
      if (order < 0 || (order == 0 && !Arrays.equals(sha256, previous.sha256()))) {
        throw new IllegalArgumentException(
            "CRL number " + number + " does not follow the accepted " + previous.number());
      }
      if (thisUpdate.isBefore(previous.thisUpdate())) {
        throw new IllegalArgumentException("the CRL is older than the accepted one");
      }
    }
    return candidate;
  }

  /** The CRL number: an OCTET STRING wrapping a DER INTEGER (RFC 5280 5.2.3). */
  static BigInteger crlNumber(X509CRL crl) {
    return crlNumber(crl.getExtensionValue(CRL_NUMBER));
  }

  /** Parses the DER extension value of a CRL number; package-private for tests. */
  static BigInteger crlNumber(byte[] extension) {
    if (extension == null) {
      throw new IllegalArgumentException("the CRL has no CRL number");
    }
    byte[] value = derValue(derValue(extension, 0x04), 0x02);
    if (value.length == 0 || value.length > 21 || value[0] < 0) {
      throw new IllegalArgumentException(
          "the CRL number is not a non-negative integer of at most 20 octets");
    }
    BigInteger number = new BigInteger(value);
    if (number.bitLength() > 160) {
      throw new IllegalArgumentException(
          "the CRL number is not a non-negative integer of at most 20 octets");
    }
    return number;
  }

  /** The contents of the single DER element of {@code tag} that fills {@code der}. */
  private static byte[] derValue(byte[] der, int tag) {
    if (der.length < 2 || (der[0] & 0xff) != tag) {
      throw new IllegalArgumentException("malformed CRL number");
    }
    int first = der[1] & 0xff;
    int start = 2;
    int length;
    if (first < 0x80) {
      length = first;
    } else {
      int octets = first & 0x7f;
      if (octets == 0 || octets > 2 || der.length < start + octets) {
        throw new IllegalArgumentException("malformed CRL number");
      }
      length = 0;
      for (int i = 0; i < octets; i++) {
        length = (length << 8) | (der[start + i] & 0xff);
      }
      start += octets;
    }
    if (start + length != der.length) {
      throw new IllegalArgumentException("malformed CRL number");
    }
    return Arrays.copyOfRange(der, start, start + length);
  }
}
