package com.psc.core.identityaccess.internal.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.TestCa;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CRL revocation for the internal listeners (1.7 L4): revoked certificates are refused, updates are
 * picked up, and anything doubtful fails closed (bad signature or issuer, unsupported or missing
 * fields, rollback, expiry past the grace).
 */
class CrlRevocationTest {

  private static final TestCa CA = TestCa.create("psc-unit-crl-ca");
  private static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");
  private static final Duration GRACE = Duration.ofHours(1);
  private static final Duration MAX_AGE = Duration.ofDays(2);

  @TempDir Path dir;

  private final MutableClock clock = new MutableClock(NOW);
  private final X509Certificate good = CA.client("CN=psc-scanner,O=PSC Test").chain()[0];
  private final X509Certificate bad = CA.client("CN=psc-dlp,O=PSC Test").chain()[0];

  private Path crl(long number, X509Certificate... revoked) {
    return CA.writeCrl(
        dir.resolve("ca.crl"), NOW.minusSeconds(60), NOW.plus(Duration.ofDays(1)), number, revoked);
  }

  private CrlRevocation revocation(Path file) {
    return new CrlRevocation(file, CA.certificate(), GRACE, MAX_AGE, clock, "test");
  }

  /** Rewrites the file and moves its modification time so the change is seen. */
  private void replace(Path file, long number, X509Certificate... revoked) throws Exception {
    crl(number, revoked);
    Files.setLastModifiedTime(file, FileTime.from(clock.instant().plusSeconds(number)));
    clock.advance(CrlRevocation.RECHECK);
  }

  @Test
  void aRevokedCertificateIsRefusedAndOthersPass() {
    CrlRevocation revocation = revocation(crl(1, bad));
    assertThat(revocation.problem(bad)).contains(CrlRevocation.REVOKED);
    assertThat(revocation.problem(good)).isEmpty();
  }

  @Test
  void aNewerCrlIsPickedUpAfterTheRecheckInterval() throws Exception {
    Path file = crl(1);
    CrlRevocation revocation = revocation(file);
    assertThat(revocation.problem(bad)).isEmpty();
    replace(file, 2, bad);
    assertThat(revocation.problem(bad)).contains(CrlRevocation.REVOKED);
  }

  @Test
  void aRolledBackCrlIsRefusedAndTheLastGoodOneKept() throws Exception {
    Path file = crl(5, bad);
    CrlRevocation revocation = revocation(file);
    replace(file, 4);
    assertThat(revocation.problem(bad)).contains(CrlRevocation.REVOKED);
  }

  @Test
  void anInvalidReplacementKeepsTheLastGoodCrl() throws Exception {
    Path file = crl(1, bad);
    CrlRevocation revocation = revocation(file);
    Files.writeString(file, "not a CRL");
    clock.advance(CrlRevocation.RECHECK);
    assertThat(revocation.problem(bad)).contains(CrlRevocation.REVOKED);
    assertThat(revocation.problem(good)).isEmpty();
  }

  @Test
  void aStaleCrlFailsClosedAfterTheGrace() {
    CrlRevocation revocation = revocation(crl(1));
    clock.set(NOW.plus(Duration.ofDays(1)).plus(GRACE));
    assertThat(revocation.problem(good)).isEmpty();
    clock.advance(Duration.ofSeconds(1));
    assertThat(revocation.problem(good)).contains(CrlRevocation.UNKNOWN);
  }

  @Test
  void aStaleCrlRecoversWhenAFreshOneArrives() throws Exception {
    Path file = crl(1);
    CrlRevocation revocation = revocation(file);
    clock.set(NOW.plus(Duration.ofDays(3)));
    assertThat(revocation.problem(good)).contains(CrlRevocation.UNKNOWN);
    CA.writeCrl(file, clock.instant(), clock.instant().plus(Duration.ofDays(1)), 2);
    Files.setLastModifiedTime(file, FileTime.from(clock.instant()));
    clock.advance(CrlRevocation.RECHECK);
    assertThat(revocation.problem(good)).isEmpty();
  }

  @Test
  void startUpRefusesAMissingFile() {
    assertThatThrownBy(() -> revocation(dir.resolve("missing.crl")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cannot use the test CRL");
  }

  @Test
  void startUpRefusesACrlSignedByAnotherKey() {
    Path file =
        CA.writeCrl(
            dir.resolve("forged.crl"), TestCa.newKeyPair(), NOW, NOW.plus(Duration.ofDays(1)), 1);
    assertThatThrownBy(() -> revocation(file)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void startUpRefusesACrlFromAnotherCa() {
    Path file =
        TestCa.create("psc-unit-other-ca")
            .writeCrl(dir.resolve("other.crl"), NOW, NOW.plus(Duration.ofDays(1)), 1);
    assertThatThrownBy(() -> revocation(file))
        .isInstanceOf(IllegalStateException.class)
        .hasRootCauseMessage("the CRL issuer is not the listener's CA");
  }

  @Test
  void startUpRefusesMissingFieldsAndUnsupportedCrls() {
    Path noNext = CA.writeCrl(dir.resolve("a.crl"), NOW, null, 1);
    assertThatThrownBy(() -> revocation(noNext)).hasRootCauseMessage("the CRL has no next update");
    Path noNumber = CA.writeCrl(dir.resolve("b.crl"), NOW, NOW.plus(Duration.ofDays(1)), -1);
    assertThatThrownBy(() -> revocation(noNumber)).hasRootCauseMessage("the CRL has no CRL number");
    Path delta = CA.writeDeltaCrl(dir.resolve("c.crl"), NOW, NOW.plus(Duration.ofDays(1)), 1);
    assertThatThrownBy(() -> revocation(delta))
        .rootCause()
        .hasMessageContaining("unsupported critical CRL extensions");
    Path future =
        CA.writeCrl(
            dir.resolve("d.crl"), NOW.plus(Duration.ofHours(1)), NOW.plus(Duration.ofDays(1)), 1);
    assertThatThrownBy(() -> revocation(future)).hasRootCauseMessage("the CRL is not yet valid");
  }

  @Test
  void startUpRefusesAnExpiredCrlAndAnUnboundedGrace() {
    Path expired =
        CA.writeCrl(
            dir.resolve("e.crl"), NOW.minus(Duration.ofDays(3)), NOW.minus(Duration.ofDays(2)), 1);
    assertThatThrownBy(() -> revocation(expired))
        .rootCause()
        .hasMessageContaining("past its next update");
    Path fine = crl(1);
    assertThatThrownBy(() ->
            new CrlRevocation(fine, CA.certificate(), Duration.ofDays(2), MAX_AGE, clock, "test"))
        .hasMessageContaining("grace");
    assertThatThrownBy(() ->
            new CrlRevocation(fine, CA.certificate(), GRACE, Duration.ofDays(8), clock, "test"))
        .hasMessageContaining("maximum age");
  }

  @Test
  void anEqualNumberWithOtherContentIsRefused() throws Exception {
    Path file = crl(3, bad);
    CrlRevocation revocation = revocation(file);
    replace(file, 3);
    assertThat(revocation.problem(bad)).contains(CrlRevocation.REVOKED);
  }

  @Test
  void aReplacementWithAnOlderThisUpdateIsRefused() throws Exception {
    Path file =
        CA.writeCrl(
            dir.resolve("ca.crl"), NOW.minusSeconds(60), NOW.plus(Duration.ofDays(1)), 1, bad);
    CrlRevocation revocation = revocation(file);
    CA.writeCrl(file, NOW.minus(Duration.ofHours(2)), NOW.plus(Duration.ofDays(1)), 2);
    Files.setLastModifiedTime(file, FileTime.from(NOW.plusSeconds(5)));
    clock.advance(CrlRevocation.RECHECK);
    assertThat(revocation.problem(bad)).contains(CrlRevocation.REVOKED);
  }

  @Test
  void anExpiredReplacementIsRefusedAndTheLastGoodCrlKept() throws Exception {
    Path file = crl(1, bad);
    CrlRevocation revocation = revocation(file);
    CA.writeCrl(file, NOW.minusSeconds(30), NOW.minus(Duration.ofHours(2)), 2);
    Files.setLastModifiedTime(file, FileTime.from(NOW.plusSeconds(5)));
    clock.advance(CrlRevocation.RECHECK);
    assertThat(revocation.problem(bad)).contains(CrlRevocation.REVOKED);
  }

  @Test
  void aCrlOlderThanTheMaximumAgeIsUnusable() {
    CrlRevocation revocation =
        revocation(
            CA.writeCrl(
                dir.resolve("long.crl"), NOW.minusSeconds(60), NOW.plus(Duration.ofDays(5)), 1));
    clock.set(NOW.plus(MAX_AGE));
    assertThat(revocation.problem(good)).contains(CrlRevocation.UNKNOWN);
  }

  @Test
  void aChangedFileWithTheSameTimestampIsFoundByTheFullReload() throws Exception {
    Path file = crl(1);
    CrlRevocation revocation = revocation(file);
    FileTime kept = Files.getLastModifiedTime(file);
    crl(2, bad);
    Files.setLastModifiedTime(file, kept);
    clock.advance(CrlRevocation.FULL_RELOAD);
    assertThat(revocation.problem(bad)).contains(CrlRevocation.REVOKED);
  }

  @Test
  void unsupportedEntriesWeakSignaturesAndCasWithoutCrlSignAreRefused() {
    for (TestCa.CrlVariant variant : TestCa.CrlVariant.values()) {
      Path file =
          CA.writeCrl(
              dir.resolve(variant + ".crl"), variant, NOW, NOW.plus(Duration.ofDays(1)), 1, bad);
      assertThatThrownBy(() -> revocation(file))
          .as(variant.name())
          .isInstanceOf(IllegalStateException.class);
    }
    TestCa noCrlSign = TestCa.createWithoutCrlSign("psc-unit-no-crlsign");
    Path file = noCrlSign.writeCrl(dir.resolve("n.crl"), NOW, NOW.plus(Duration.ofDays(1)), 1);
    assertThatThrownBy(
            () -> new CrlRevocation(file, noCrlSign.certificate(), GRACE, MAX_AGE, clock, "test"))
        .hasMessageContaining("cRLSign");
  }

  @Test
  void anOversizedFileIsRefused() throws Exception {
    Path file = dir.resolve("big.crl");
    try (var out = Files.newOutputStream(file)) {
      out.write(new byte[(int) CrlRevocation.MAX_BYTES + 1]);
    }
    assertThatThrownBy(() -> revocation(file)).rootCause().hasMessageContaining("larger than");
  }

  @Test
  void crlNumberParsingIsStrict() {
    assertThat(CrlRevocation.crlNumber(new byte[] {0x04, 0x03, 0x02, 0x01, 0x07}))
        .isEqualTo(java.math.BigInteger.valueOf(7));
    // Negative, trailing bytes, wrong tags, truncated long-form length.
    for (byte[] bad :
        new byte[][] {
          {0x04, 0x03, 0x02, 0x01, (byte) 0x80},
          {0x04, 0x04, 0x02, 0x01, 0x07, 0x00},
          {0x04, 0x03, 0x03, 0x01, 0x07},
          {0x05, 0x03, 0x02, 0x01, 0x07},
          {0x04, (byte) 0x82, 0x00},
        }) {
      assertThatThrownBy(() -> CrlRevocation.crlNumber(bad))
          .isInstanceOf(IllegalArgumentException.class);
    }
    byte[] tooLong = new byte[2 + 2 + 22];
    tooLong[0] = 0x04;
    tooLong[1] = 24;
    tooLong[2] = 0x02;
    tooLong[3] = 22;
    tooLong[4] = 0x01;
    assertThatThrownBy(() -> CrlRevocation.crlNumber(tooLong))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aStaleCrlIsAnOutageTheCallerRetriesAndARevokedCertificateIsNot() {
    assertThat(PipelineSecurityConfig.refusalStatus(CrlRevocation.UNKNOWN))
        .isEqualTo(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(PipelineSecurityConfig.refusalStatus(CrlRevocation.REVOKED))
        .isEqualTo(org.springframework.http.HttpStatus.FORBIDDEN);
    assertThat(ToolSecurityConfig.refusalStatus(CrlRevocation.UNKNOWN))
        .isEqualTo(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(ToolSecurityConfig.refusalStatus(CrlRevocation.REVOKED))
        .isEqualTo(org.springframework.http.HttpStatus.UNAUTHORIZED);
  }

  /** A clock the test moves. */
  private static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(Instant now) {
      this.now = now;
    }

    void advance(Duration duration) {
      now = now.plus(duration);
    }

    void set(Instant instant) {
      now = instant;
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
