package com.psc.core.audit.internal.merkle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.shared.persistence.AwsWorkload;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Settings of the anchor store: complete and without contradiction, or no store at all. */
class AnchorStoresTest {

  private static final String CELL_12 =
      "jdbc:postgresql://psc-cell-12-prod-business-g3.abc123def456.eu-west-1.rds.amazonaws.com"
          + ":5432/psc?sslmode=verify-full&sslrootcert=/etc/psc/rds-ca.pem";

  @TempDir Path dir;

  private static Map<String, String> s3() {
    return AnchorBuckets.settings("psc-prod-eu1-audit-anchors");
  }

  @Test
  void eachStoreOpensWithItsSettings() throws IOException {
    assertThat(AnchorStores.forBatcher(s3())).isInstanceOf(S3AnchorStore.class);
    assertThat(AnchorStores.forVerifier(s3())).isInstanceOf(S3AnchorStore.class);
    assertThat(
            AnchorStores.forBatcher(
                Map.of("PSC_AUDIT_ANCHOR_STORE", "local", "PSC_AUDIT_ANCHOR_DIR", dir.toString())))
        .isInstanceOf(LocalAnchorStore.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "PSC_AUDIT_ANCHOR_STORE",
        "PSC_AUDIT_ANCHOR_BUCKET",
        "PSC_AUDIT_ANCHOR_REGION",
        "PSC_AUDIT_ANCHOR_OWNER",
        "PSC_AUDIT_ANCHOR_LOCK_MODE",
        "PSC_AUDIT_ANCHOR_LOCK_DAYS"
      })
  void everySettingIsNeeded(String name) {
    Map<String, String> env = s3();
    env.remove(name);
    assertThatIllegalArgumentException()
        .isThrownBy(() -> AnchorStores.forVerifier(env))
        .withMessageContaining(name);
  }

  @ParameterizedTest
  @CsvSource({
    "PSC_AUDIT_ANCHOR_STORE,S3",
    "PSC_AUDIT_ANCHOR_BUCKET,arn:aws:s3:::x",
    "PSC_AUDIT_ANCHOR_BUCKET,../x",
    "PSC_AUDIT_ANCHOR_REGION,evil.example/",
    "PSC_AUDIT_ANCHOR_OWNER,12345",
    "PSC_AUDIT_ANCHOR_LOCK_MODE,NONE",
    "PSC_AUDIT_ANCHOR_LOCK_DAYS,0",
    "PSC_AUDIT_ANCHOR_DIR,/anchors",
    "PSC_AUDIT_ANCHOR_BUCKET,anchors-abc-s3alias",
    "PSC_AUDIT_ANCHOR_BUCKET,anchors--euc1-az1--x-s3",
    "AWS_CONTAINER_SERVICE_ENDPOINT,http://localhost",
    "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI,@attacker.example/x",
    "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI,.attacker.example/x",
    "HTTPS_PROXY,http://localhost",
    "http_proxy,http://localhost",
    "AWS_CONTAINER_CREDENTIALS_FULL_URI,https://attacker.example/",
    "AWS_CONTAINER_CREDENTIALS_FULL_URI,http://169.254.170.23.attacker.example/v1/credentials",
    "AWS_ENDPOINT_URL,http://localhost",
    "AWS_ENDPOINT_URL_S3,http://localhost"
  })
  void wrongOrContradictorySettingsAreRefused(String name, String value) {
    Map<String, String> env = s3();
    env.put(name, value);
    assertThatIllegalArgumentException()
        .isThrownBy(() -> AnchorStores.forVerifier(env))
        .withMessageContaining(name);
  }

  @Test
  void aLocalStoreTakesNoBucketAndNoSettingIsGuessed() {
    Map<String, String> env = new HashMap<>(s3());
    env.put("PSC_AUDIT_ANCHOR_STORE", "local");
    env.put("PSC_AUDIT_ANCHOR_DIR", dir.toString());
    assertThatThrownBy(() -> AnchorStores.forBatcher(env))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> AnchorStores.forBatcher(Map.of("PSC_AUDIT_ANCHOR_DIR", dir.toString())))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void awsSettingsAsSystemPropertiesAreRefused() {
    for (String name :
        List.of("aws.endpointUrlS3", "aws.accessKeyId", "https.proxyHost", "socksProxyHost")) {
      assertThatIllegalArgumentException()
          .isThrownBy(() -> AwsWorkload.refuseOtherSources(Map.of(), List.of(name)));
    }
  }

  @Test
  void credentialsComeFromTheWorkloadOnly() {
    assertThat(AwsWorkload.credentials())
        .isInstanceOf(software.amazon.awssdk.auth.credentials.ContainerCredentialsProvider.class);
    AwsWorkload.refuseOtherSources(
        Map.of("AWS_CONTAINER_CREDENTIALS_FULL_URI", "http://169.254.170.23/v1/credentials"),
        List.of("java.home", "http.nonProxyHosts"));
    AwsWorkload.refuseOtherSources(
        Map.of("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", "/v2/credentials/0f0e-0d0c"), List.of());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "jdbc:postgresql://db/psc?user=psc_owner",
        "jdbc:postgresql://db/psc?ssl=true&PASSWORD=x",
        "jdbc:postgresql://db/psc?options=-c%20psc.cluster_id=prod-eu-1",
        "jdbc:postgresql://db/psc?sslmode=require&sslfactory=x",
        "jdbc:other://db/psc",
        "db/psc"
      })
  void aDatabaseAddressBringsNoUserAndNoOtherDriver(String url) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> AnchorStores.databaseUrl(Map.of("PSC_DB_URL", url)))
        .withMessageNotContaining(url);
    String tls = "jdbc:postgresql://db:5432/psc?sslmode=verify-full&sslrootcert=/ca.pem";
    assertThat(AnchorStores.databaseUrl(Map.of("PSC_DB_URL", tls))).isEqualTo(tls);
  }

  /** ADR-0017 amendment 5: no Netty, no Apache HTTP client and no native code. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4",
        "psc-cell-12-dev-audit-anchors-eu-north-1-a1b2c3d4",
        "psc-cell-12-prod-evidence-eu-north-1-a1b2c3d4"
      })
  void theArchiveMustBeOfTheSameCell(String bucket) {
    assertThatIllegalArgumentException()
        .isThrownBy(() ->
            AnchorStores.database(Map.of("PSC_DB_URL", CELL_12, "PSC_AUDIT_ANCHOR_BUCKET", bucket)))
        .withMessageContaining("same cell");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient",
        "software.amazon.awssdk.http.apache.ApacheHttpClient",
        "software.amazon.awssdk.http.apache5.Apache5HttpClient",
        "software.amazon.awssdk.crt.CRT"
      })
  void theAwsLibraryBringsNoOtherHttpClient(String name) {
    assertThatThrownBy(() -> Class.forName(name)).isInstanceOf(ClassNotFoundException.class);
  }
}
