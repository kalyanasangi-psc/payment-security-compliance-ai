package com.psc.core.evidence.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.evidence.UploadTarget;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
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
    assertThatThrownBy(() -> new LocalUploadTarget(profiles("prod")))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new LocalUploadTarget(profiles()))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void returnsAPresignedFormForAReservedHostOnly() {
    UploadTarget.PresignedUpload presigned =
        new LocalUploadTarget(profiles("test"))
            .presign("t/u/k", "application/pdf", 2048, Duration.ofMinutes(15));
    assertThat(presigned.url()).endsWith(".invalid/upload").startsWith("https://");
    assertThat(presigned.fields())
        .containsEntry("key", "t/u/k")
        .containsEntry("Content-Type", "application/pdf")
        .containsEntry("x-psc-content-length-range", "1,2048");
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
