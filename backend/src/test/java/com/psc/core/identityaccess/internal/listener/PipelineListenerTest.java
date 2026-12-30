package com.psc.core.identityaccess.internal.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.audit.AuditLog;
import com.psc.core.shared.security.PipelineIdentity;
import com.psc.core.support.TestCa;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Map;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

/**
 * Start-up refusals and certificate checks of the pipeline listener (1.5c): configuration is
 * mandatory outside local/test, the trust store must be exactly the pipeline CA, and only leaves
 * issued directly by it with the clientAuth usage count (review 1.5c M4, L6).
 */
class PipelineListenerTest {

  private static final String SCANNER = "CN=psc-scanner,OU=pipeline,O=PSC Test";
  private static final String PARSER = "CN=psc-parser,OU=pipeline,O=PSC Test";
  private static final String DLP = "CN=psc-dlp,OU=pipeline,O=PSC Test";
  private static final String SWEEPER = "CN=psc-sweeper,OU=pipeline,O=PSC Test";
  private static final String PASSWORD = TestCa.STORE_PASSWORD;

  private static final TestCa CA = TestCa.create("psc-unit-pipeline-ca");

  @TempDir static Path dir;

  private static Path trust;
  private static Path server;
  private static Path crl;
  private static java.security.cert.X509Certificate revoked;

  private final ObjectProvider<AuditLog> audit =
      new StaticListableBeanFactory(Map.of()).getBeanProvider(AuditLog.class);

  @BeforeAll
  static void stores() {
    trust = CA.writeTrustStore(dir, "trust");
    server = CA.server().write(dir, "server");
    revoked = CA.client(SCANNER).chain()[0];
    java.time.Instant now = java.time.Instant.now();
    crl =
        CA.writeCrl(
            dir.resolve("pipeline.crl"),
            now.minusSeconds(60),
            now.plus(java.time.Duration.ofDays(1)),
            1,
            revoked);
  }

  private static MockEnvironment profile(String name) {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles(name);
    return environment;
  }

  private PipelineListener listener(
      String profile, Path trustStore, String trustPassword, String keyPassword, String dlp) {
    return listener(profile, trustStore, trustPassword, keyPassword, dlp, crl);
  }

  private PipelineListener listener(
      String profile,
      Path trustStore,
      String trustPassword,
      String keyPassword,
      String dlp,
      Path crlFile) {
    return new PipelineListener(
        profile(profile),
        audit,
        0,
        trustStore == null ? "" : trustStore.toString(),
        trustPassword,
        server.toString(),
        keyPassword,
        SCANNER,
        PARSER,
        dlp,
        SWEEPER,
        "CN=psc-collector,OU=pipeline,O=PSC Test",
        "CN=psc-tester,OU=pipeline,O=PSC Test",
        crlFile == null ? "" : crlFile.toString(),
        java.time.Duration.ofHours(1),
        java.time.Duration.ofDays(1));
  }

  @Test
  void outsideLocalAndTestACrlIsRequired() {
    assertThatThrownBy(() -> listener("prod", trust, PASSWORD, PASSWORD, DLP, null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("psc.pipeline.crl");
    assertThat(listener("test", trust, PASSWORD, PASSWORD, DLP, null).enabled()).isTrue();
  }

  @Test
  void aRevokedScannerCertificateIsRefused() {
    PipelineListener listener = listener("prod", trust, PASSWORD, PASSWORD, DLP);
    assertThat(listener.leafProblem(revoked)).contains(CrlRevocation.REVOKED);
    assertThat(listener.leafProblem(CA.client(SCANNER).chain()[0])).isEmpty();
  }

  private static Path store(String name, java.security.cert.Certificate... certificates)
      throws Exception {
    KeyStore store = KeyStore.getInstance("PKCS12");
    store.load(null, null);
    for (int i = 0; i < certificates.length; i++) {
      store.setCertificateEntry("c" + i, certificates[i]);
    }
    Path file = dir.resolve(name + ".p12");
    try (OutputStream out = Files.newOutputStream(file)) {
      store.store(out, PASSWORD.toCharArray());
    }
    return file;
  }

  @Test
  void outsideLocalAndTestTheListenerIsMandatory() {
    assertThatThrownBy(() -> listener("prod", null, "", "", DLP))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("psc.pipeline.trust-store");
    assertThat(listener("test", null, "", "", DLP).enabled()).isFalse();
    assertThat(listener("local", null, "", "", DLP).enabled()).isFalse();
  }

  @Test
  void outsideLocalAndTestStorePasswordsAreRequired() {
    assertThatThrownBy(() -> listener("prod", trust, "", PASSWORD, DLP))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("passwords");
    assertThatThrownBy(() -> listener("prod", trust, PASSWORD, "", DLP))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("passwords");
    assertThat(listener("prod", trust, PASSWORD, PASSWORD, DLP).enabled()).isTrue();
  }

  @Test
  void theTrustStoreMustBeExactlyOneCaCertificate() throws Exception {
    Path two = store("two", CA.certificate(), TestCa.create("psc-unit-other-ca").certificate());
    assertThatThrownBy(() -> listener("prod", two, PASSWORD, PASSWORD, DLP))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("exactly one");
    Path leaf = store("leaf", CA.client(SCANNER).chain()[0]);
    assertThatThrownBy(() -> listener("prod", leaf, PASSWORD, PASSWORD, DLP))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not a CA");
  }

  @Test
  void subjectsAreRequiredAndDistinct() {
    assertThatThrownBy(() -> listener("prod", trust, PASSWORD, PASSWORD, SCANNER))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("distinct");
    assertThatThrownBy(() -> listener("prod", trust, PASSWORD, PASSWORD, ""))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("subjects.dlp");
  }

  @Test
  void onlyDirectClientCertificatesMapToIdentities() {
    PipelineListener listener = listener("prod", trust, PASSWORD, PASSWORD, DLP);
    var direct = CA.client(DLP).chain()[0];
    assertThat(listener.leafProblem(direct)).isEmpty();
    assertThat(listener.identityOf(direct)).contains(PipelineIdentity.DLP);
    assertThat(listener.leafProblem(CA.intermediate("psc-unit-sub").client(DLP).chain()[0]))
        .contains("issuer_not_pipeline_ca");
    assertThat(listener.leafProblem(CA.leaf(DLP, KeyPurposeId.id_kp_serverAuth).chain()[0]))
        .contains("not_a_client_certificate");
    assertThat(listener.identityOf(CA.client("CN=psc-other,O=PSC Test").chain()[0])).isEmpty();

    // Audit details carry a fingerprint, never attacker-chosen certificate text.
    var foreign = TestCa.create("4111111111111111").client("CN=4111111111111111").chain()[0];
    Map<String, String> details = listener.certificateDetails(foreign);
    assertThat(details).containsEntry("issuer", "unrecognised").containsKey("certificateSha256");
    assertThat(details.toString()).doesNotContain("4111111111111111");
    assertThat(listener.certificateDetails(direct).get("issuer")).contains("psc-unit-pipeline-ca");
  }
}
