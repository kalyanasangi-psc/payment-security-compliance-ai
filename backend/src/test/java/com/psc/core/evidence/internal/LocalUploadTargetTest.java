package com.psc.core.evidence.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.evidence.UploadTarget;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Profile;
import org.springframework.mock.env.MockEnvironment;

/**
 * The storage port fails closed outside local and test (ADR-0010 amendment 2): its only
 * implementation is profile-restricted and refuses other profiles, so without the 1.5c S3 presigner
 * the evidence service has no upload target and Core does not start.
 */
class LocalUploadTargetTest {

  private static MockEnvironment profiles(String... active) {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles(active);
    return environment;
  }

  @Test
  void refusesProfilesOtherThanLocalAndTest() {
    assertThatThrownBy(() -> new LocalUploadTarget(profiles("prod"), "", ""))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new LocalUploadTarget(profiles(), "", ""))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void returnsAPresignedFormForAReservedHostOnly() {
    UploadTarget.PresignedUpload presigned =
        new LocalUploadTarget(profiles("test"), "", "")
            .presign("t/u/k", "application/pdf", 2048, Duration.ofMinutes(15));
    assertThat(presigned.url()).endsWith(".invalid/upload").startsWith("https://");
    assertThat(presigned.fields())
        .containsEntry("key", "t/u/k")
        .containsEntry("Content-Type", "application/pdf")
        .containsEntry("x-psc-content-length-range", "1,2048");
  }

  @Test
  void signsEveryFieldForTheLocalReceiver(@TempDir Path dir) throws Exception {
    Path key = Files.writeString(dir.resolve("key"), "0b".repeat(32) + "\n");
    UploadTarget.PresignedUpload presigned =
        new LocalUploadTarget(
                profiles("local"), "http://localhost:5173/local-upload", key.toString())
            .presign("t/u/k", "text/csv", 2048, Duration.ofMinutes(15));
    assertThat(presigned.url()).isEqualTo("http://localhost:5173/local-upload");
    assertThat(presigned.fields())
        .containsEntry("x-psc-expires", Long.toString(presigned.expiresAt().getEpochSecond()));
    // Computed independently; the receiver's test checks the same form (test_local_service.py).
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(HexFormat.of().parseHex("0b".repeat(32)), "HmacSHA256"));
    String text =
        "psc-local-upload-v1\nt/u/k\ntext/csv\n1,2048\n" + presigned.expiresAt().getEpochSecond();
    assertThat(presigned.fields())
        .containsEntry("x-psc-signature", HexFormat.of().formatHex(mac.doFinal(text.getBytes())));
  }

  @Test
  void refusesAnotherMachineAHalfConfigurationAndABadKey(@TempDir Path dir) throws Exception {
    String good = Files.writeString(dir.resolve("key"), "0b".repeat(32)).toString();
    String shorter = Files.writeString(dir.resolve("short"), "0b0b").toString();
    String local = "http://localhost:5173/local-upload";
    for (String[] bad :
        new String[][] {
          {"http://files.example.test/up", good},
          {"/local-upload", good},
          {local, ""},
          {"", good},
          {local, shorter},
          {local, dir.resolve("missing").toString()}
        }) {
      assertThatThrownBy(() -> new LocalUploadTarget(profiles("local"), bad[0], bad[1]))
          .as(String.join(" ", bad))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  /** Every upload target in the code base is limited to the local and test profiles. */
  @Test
  void everyUploadTargetIsProfileRestrictedUntilTheS3Presigner() {
    List<JavaClass> targets =
        new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.psc.core")
                .stream()
                .filter(c -> !c.isInterface() && c.isAssignableTo(UploadTarget.class))
                .toList();
    assertThat(targets).hasSize(1);
    Profile profile = targets.get(0).reflect().getAnnotation(Profile.class);
    assertThat(profile).isNotNull();
    assertThat(profile.value()).containsExactly("local | test");
    // The evidence service needs an upload target: without one the context cannot start.
    assertThat(EvidenceService.class.getDeclaredConstructors()[0].getParameterTypes())
        .contains(UploadTarget.class);
  }
}
