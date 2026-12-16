package com.psc.core.identityaccess.internal.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.audit.AuditLog;
import com.psc.core.support.TestCa;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

/** Start-up refusals and identity checks of the internal tool listener (1.6a). */
class ToolListenerTest {

  private static final String AI = "CN=ai-orchestrator,OU=ai,O=PSC Test";
  private static final String PASSWORD = TestCa.STORE_PASSWORD;
  private static final TestCa CA = TestCa.create("psc-unit-internal-ca");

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
    revoked = CA.client(AI).chain()[0];
    java.time.Instant now = java.time.Instant.now();
    crl =
        CA.writeCrl(
            dir.resolve("tools.crl"),
            now.minusSeconds(60),
            now.plus(java.time.Duration.ofDays(1)),
            1,
            revoked);
  }

  private ToolListener listener(String profile, Path trustStore, String password, String subject) {
    return listener(profile, trustStore, password, subject, crl);
  }

  private ToolListener listener(
      String profile, Path trustStore, String password, String subject, Path crlFile) {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles(profile);
    return new ToolListener(
        environment,
        audit,
        0,
        trustStore == null ? "" : trustStore.toString(),
        password,
        server.toString(),
        password,
        subject,
        crlFile == null ? "" : crlFile.toString(),
        java.time.Duration.ofHours(1),
        java.time.Duration.ofDays(1));
  }

  @Test
  void outsideLocalAndTestACrlIsRequired() {
    assertThatThrownBy(() -> listener("prod", trust, PASSWORD, AI, null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("psc.tools.crl");
    assertThat(listener("test", trust, PASSWORD, AI, null).enabled()).isTrue();
  }

  @Test
  void aRevokedAiCertificateIsRefused() {
    ToolListener listener = listener("prod", trust, PASSWORD, AI);
    assertThat(listener.leafProblem(revoked)).contains(CrlRevocation.REVOKED);
    assertThat(listener.leafProblem(CA.client(AI).chain()[0])).isEmpty();
  }

  @Test
  void outsideLocalAndTestTheListenerAndItsSecretsAreMandatory() {
    assertThatThrownBy(() -> listener("prod", null, "", AI))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("psc.tools.trust-store");
    assertThatThrownBy(() -> listener("prod", trust, "", AI))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("passwords");
    assertThatThrownBy(() -> listener("prod", trust, PASSWORD, ""))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("psc.tools.subject");
    assertThat(listener("test", null, "", "").enabled()).isFalse();
    assertThat(listener("prod", trust, PASSWORD, AI).enabled()).isTrue();
  }

  @Test
  void onlyTheAiOrchestratorSubjectIsAccepted() {
    assertThatThrownBy(() -> listener("prod", trust, PASSWORD, "CN=psc-scanner,O=PSC Test"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ai-orchestrator");
    assertThatThrownBy(
            () -> listener("prod", trust, PASSWORD, "CN=ai-orchestrator,CN=other,O=PSC Test"))
        .isInstanceOf(IllegalStateException.class);
    ToolListener listener = listener("prod", trust, PASSWORD, AI);
    var ai = CA.client(AI).chain()[0];
    assertThat(listener.isAiService(ai)).isTrue();
    assertThat(listener.leafProblem(ai)).isEmpty();
    assertThat(listener.isAiService(CA.client("CN=ai-orchestrator,O=Other").chain()[0])).isFalse();
    assertThat(listener.leafProblem(CA.intermediate("psc-unit-sub").client(AI).chain()[0]))
        .contains("issuer_not_internal_ca");
    assertThat(ToolListener.isToolPath("/internal/tools/get_requirement")).isTrue();
    assertThat(ToolListener.isToolPath("/%69nternal/TOOLS/x")).isTrue();
    assertThat(ToolListener.isToolPath("/internal/evidence/uploads/x/received")).isFalse();
  }
}
