package com.psc.core.audit.internal.merkle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;

class AwsDatabaseTest {

  private static final String HOST =
      "psc-cell-12-prod-business-g3.abc123def456.eu-west-1.rds.amazonaws.com";
  private static final String TLS = "?sslmode=verify-full&sslrootcert=/etc/psc/rds-ca.pem";

  private static AwsDatabase parse(String url) {
    return parse(url, "psc-cell-12-prod-audit-anchors-eu-north-1-a1b2c3d4");
  }

  private static AwsDatabase parse(String url, String bucket) {
    return AwsDatabase.of(Map.of("PSC_DB_URL", url, "PSC_AUDIT_ANCHOR_BUCKET", bucket));
  }

  @Test
  void theAddressOfABusinessDatabaseIsTaken() {
    AwsDatabase database = parse("jdbc:postgresql://" + HOST + ":5432/psc" + TLS);
    assertThat(database)
        .isEqualTo(
            new AwsDatabase(HOST, "psc-cell-12-prod", 3, 5432, "eu-west-1", "/etc/psc/rds-ca.pem"));
    assertThat(database.restored()).isTrue();
    assertThat(
            parse("jdbc:postgresql://" + HOST.replace("-g3.", "-g1.") + ":5432/psc" + TLS)
                .restored())
        .isFalse();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4",
        "psc-cell-12-dev-audit-anchors-eu-north-1-a1b2c3d4",
        "psc-cell-12-prod-evidence-eu-north-1-a1b2c3d4"
      })
  void theArchiveMustBeOfTheSameCell(String bucket) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> parse("jdbc:postgresql://" + HOST + ":5432/psc" + TLS, bucket))
        .withMessageContaining("same cell");
  }

  @Test
  void nothingReplacesTheCheckOfTheServer() {
    AwsDatabase database = parse("jdbc:postgresql://" + HOST + ":5432/psc" + TLS);
    assertThat(database.properties("psc_audit", "t", Map.of("socketFactory", "x")))
        .containsEntry("sslmode", "verify-full")
        .containsEntry("sslrootcert", "/etc/psc/rds-ca.pem")
        .containsEntry("gssEncMode", "disable")
        .containsEntry("user", "psc_audit");
    for (String key :
        List.of(
            "sslmode", "sslrootcert", "gssEncMode", "user", "sslfactory", "sslhostnameverifier")) {
      assertThatIllegalArgumentException()
          .as(key)
          .isThrownBy(() -> database.properties("psc_audit", "t", Map.of(key, "x")));
    }
    assertThat(AwsDatabase.Access.workload().transport()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        // Weaker or missing checks of the certificate.
        "H:5432/psc",
        "H:5432/psc?sslmode=verify-ca&sslrootcert=/ca.pem",
        "H:5432/psc?sslmode=require&sslrootcert=/ca.pem",
        "H:5432/psc?sslmode=verify-full",
        "H:5432/psc?sslrootcert=/ca.pem",
        "H:5432/psc?sslmode=verify-full&sslrootcert=/ca.pem&sslmode=disable",
        "H:5432/psc?sslmode=verify-full&sslrootcert=/ca.pem&sslhostnameverifier=x",
        "H:5432/psc?sslmode=verify-full&sslrootcert=/ca.pem&socketFactory=x",
        "H:5432/psc?sslmode=verify-full&sslrootcert=%2Fca.pem%26sslmode=disable",
        "H:5432/psc?user=psc_owner&sslmode=verify-full&sslrootcert=/ca.pem",
        // Another host, or more than one.
        "H:5432,other:5432/psc?T",
        "H,other/psc?T",
        "x@H:5432/psc?T",
        "10.0.0.1:5432/psc?T",
        "localhost:5432/psc?T",
        "H.example.com:5432/psc?T",
        "H./psc?T",
        "H/psc?T",
        "psc-cell-1-prod-checkpoint-g1.abc.eu-west-1.rds.amazonaws.com:5432/psc?T",
        "psc-cell-1-prod-business.abc.eu-west-1.rds.amazonaws.com:5432/psc?T",
        "psc-cell-1-prod-business-g0.abc.eu-west-1.rds.amazonaws.com:5432/psc?T",
        "psc-cell-1-prod-business-g1x.abc.eu-west-1.rds.amazonaws.com:5432/psc?T",
        "copy-psc-cell-1-prod-business-g1.abc.eu-west-1.rds.amazonaws.com:5432/psc?T",
        "psc-cell-1-prod-business-g1.abc.eu-west-1.rds.amazonaws.com.evil.example:5432/psc?T",
        "psc-cell-1-prod-business-g1.abc.eu-west-1.rds.amazonawsXcom:5432/psc?T",
        "H:5432/other/psc?T",
        // A copy on the same server, which has the same certificate and login.
        "H:5432/psc_copy?T",
        "H:5432/postgres?T"
      })
  void anythingElseIsRefused(String url) {
    String full = "jdbc:postgresql://" + url.replaceFirst("\\bH\\b", HOST).replace("?T", TLS);
    assertThatIllegalArgumentException()
        .isThrownBy(() -> parse(full))
        .withMessageStartingWith("PSC_DB_URL must")
        .withMessageNotContaining("amazonaws");
  }

  @Test
  void aTokenIsForThisDatabaseAndUserAndFifteenMinutes() throws Exception {
    var credentials =
        StaticCredentialsProvider.create(
            AwsBasicCredentials.create("not-a-key-id", "not-a-secret-key"));
    String token =
        AwsDatabase.signed(credentials)
            .create(parse("jdbc:postgresql://" + HOST + ":5432/psc" + TLS), "psc_audit");
    assertThat(token).startsWith(HOST + ":5432/?").doesNotContain("not-a-secret-key");
    assertThat(List.of(token.substring(token.indexOf('?') + 1).split("&")))
        .contains("DBUser=psc_audit", "Action=connect", "X-Amz-Expires=900")
        .anyMatch(p ->
            p.matches("X-Amz-Credential=not-a-key-id%2F\\d{8}%2Feu-west-1%2Frds-db%2Faws4_request"))
        .anyMatch(p -> p.matches("X-Amz-Signature=[0-9a-f]{64}"));
  }
}
