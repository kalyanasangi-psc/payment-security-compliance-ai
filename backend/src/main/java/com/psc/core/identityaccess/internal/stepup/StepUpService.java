package com.psc.core.identityaccess.internal.stepup;

import com.psc.core.identityaccess.StepUp;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link StepUp} for other modules, backed by {@link StepUpVerifier}. */
@Service
class StepUpService implements StepUp {

  private final StepUpVerifier verifier;

  StepUpService(StepUpVerifier verifier) {
    this.verifier = verifier;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Map<String, String> verify(
      String action, String resourceType, String resourceId, Object body, String assertionHeader) {
    return verifier
        .verify(new StepUpBinding(action, resourceType, resourceId, body), assertionHeader)
        .auditDetails();
  }
}
