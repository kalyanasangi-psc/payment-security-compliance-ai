package com.psc.core.identityaccess.internal.stepup;

import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.StoredText;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** createStepUpChallenge. */
@RestController
class StepUpController {

  /** Body of createStepUpChallenge. */
  record ChallengeRequest(
      @NotBlank @Size(max = 64) String action,
      @NotBlank @Size(max = 64) String resourceType,
      @NotBlank @Size(max = 128) String resourceId,
      @NotBlank @Pattern(regexp = "^[a-f0-9]{64}$") String resourceDigest) {}

  private final StepUpChallenges challenges;
  private final Idempotency idempotency;

  StepUpController(StepUpChallenges challenges, Idempotency idempotency) {
    this.challenges = challenges;
    this.idempotency = idempotency;
  }

  @PostMapping("/api/v1/step-up/challenges")
  @Authz("createStepUpChallenge")
  @Transactional
  public ResponseEntity<Object> create(
      @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody ChallengeRequest body) {
    StoredText.requireDetail(body.resourceType());
    StoredText.requireDetail(body.resourceId());
    return idempotency.execute(
        "createStepUpChallenge",
        key,
        body,
        HttpStatus.CREATED,
        () ->
            challenges.issue(
                body.action(), body.resourceType(), body.resourceId(), body.resourceDigest()));
  }
}
