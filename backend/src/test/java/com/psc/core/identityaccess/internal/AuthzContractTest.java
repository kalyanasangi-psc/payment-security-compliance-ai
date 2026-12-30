package com.psc.core.identityaccess.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.PipelineAuthz;
import com.psc.core.shared.security.PipelineIdentity;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.ReleaseGate;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import tools.jackson.databind.JsonNode;

/**
 * Implemented operations agree with {@code openapi-core.yaml}: method + path map to the operation
 * whose {@code x-authz.action} equals {@link Authz}, and step-up flags match the permission matrix.
 */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
class AuthzContractTest {

  private record Operation(String id, String action, boolean stepUp) {}

  private static Map<String, Operation> operations() {
    Map<String, Operation> result = new HashMap<>();
    JsonNode paths = OpenApiSchemas.root().path("paths");
    for (Iterator<Map.Entry<String, JsonNode>> it = paths.properties().iterator(); it.hasNext(); ) {
      Map.Entry<String, JsonNode> path = it.next();
      for (Iterator<Map.Entry<String, JsonNode>> ops = path.getValue().properties().iterator();
          ops.hasNext(); ) {
        Map.Entry<String, JsonNode> op = ops.next();
        JsonNode authz = op.getValue().path("x-authz");
        if (!authz.isMissingNode()) {
          result.put(
              op.getKey().toUpperCase() + " " + path.getKey(),
              new Operation(
                  op.getValue().path("operationId").asString(),
                  authz.path("action").asString(),
                  authz.path("stepUp").asBoolean()));
        }
      }
    }
    return result;
  }

  @Test
  void everyAuthzMethodMatchesItsOpenApiOperation() {
    Map<String, Operation> spec = operations();
    JavaClasses classes =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.psc.core");
    List<String> problems = new ArrayList<>();
    int checked = 0;
    for (var javaClass : classes) {
      for (JavaMethod javaMethod : javaClass.getMethods()) {
        if (!javaMethod.isAnnotatedWith(Authz.class)) {
          continue;
        }
        Method method = javaMethod.reflect();
        RequestMapping type =
            AnnotatedElementUtils.findMergedAnnotation(
                method.getDeclaringClass(), RequestMapping.class);
        RequestMapping mapping =
            AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
        String prefix = type == null || type.path().length == 0 ? "" : type.path()[0];
        String suffix = mapping.path().length == 0 ? "" : mapping.path()[0];
        String path = (prefix + suffix).replaceFirst("^/api/v1", "");
        String key = mapping.method()[0].name() + " " + path;
        Operation op = spec.get(key);
        String action = method.getAnnotation(Authz.class).value();
        checked++;
        if (op == null) {
          problems.add(key + " is not in openapi-core.yaml");
          continue;
        }
        if (!op.action().equals(action) || !op.id().equals(action)) {
          problems.add(key + ": @Authz(" + action + ") but x-authz.action " + op.action());
        }
        Action matrix = Action.byOperation(action).orElse(null);
        if (matrix == null) {
          problems.add(key + ": " + action + " missing from the permission matrix");
        } else if (matrix.stepUp() != op.stepUp()) {
          problems.add(key + ": step-up flag differs from x-authz.stepUp");
        }
      }
    }
    assertThat(checked).isGreaterThanOrEqualTo(30);
    assertThat(problems).isEmpty();
  }

  /**
   * The internal pipeline carve-out (1.5c, INTERNAL_PIPELINE_CONTRACT.md): every {@link
   * PipelineAuthz} operation is a POST under {@code /internal/}, absent from the public OpenAPI,
   * without {@link Authz}, and allowed exactly the documented identities.
   */
  @Test
  void pipelineOperationsAreInternalAndMatchTheIdentityMatrix() {
    Map<String, Set<PipelineIdentity>> expected =
        Map.ofEntries(
            Map.entry(
                "POST /internal/evidence/uploads/{uploadId}/received",
                Set.of(PipelineIdentity.SCANNER)),
            Map.entry(
                "POST /internal/evidence/uploads/{uploadId}/scanned",
                Set.of(PipelineIdentity.SCANNER)),
            Map.entry(
                "POST /internal/evidence/uploads/{uploadId}/parsed",
                Set.of(PipelineIdentity.PARSER)),
            Map.entry(
                "POST /internal/evidence/uploads/{uploadId}/accepted",
                Set.of(PipelineIdentity.DLP)),
            Map.entry(
                "POST /internal/evidence/uploads/{uploadId}/rejected",
                Set.of(PipelineIdentity.PARSER, PipelineIdentity.DLP)),
            Map.entry(
                "POST /internal/evidence/uploads/{uploadId}/failed",
                Set.of(PipelineIdentity.SCANNER, PipelineIdentity.PARSER, PipelineIdentity.DLP)),
            Map.entry(
                "POST /internal/evidence/uploads/{uploadId}/cleaned",
                Set.of(PipelineIdentity.SWEEPER)),
            Map.entry("POST /internal/evidence/cleanups/claim", Set.of(PipelineIdentity.SWEEPER)),
            Map.entry("POST /internal/collections/claim", Set.of(PipelineIdentity.COLLECTOR)),
            Map.entry(
                "POST /internal/collections/{jobId}/result", Set.of(PipelineIdentity.COLLECTOR)),
            Map.entry(
                "POST /internal/collections/{jobId}/checked", Set.of(PipelineIdentity.COLLECTOR)),
            Map.entry(
                "POST /internal/collections/{jobId}/failed", Set.of(PipelineIdentity.COLLECTOR)),
            Map.entry("POST /internal/test-jobs/claim", Set.of(PipelineIdentity.TESTER)),
            Map.entry("POST /internal/test-jobs/withdrawn", Set.of(PipelineIdentity.TESTER)),
            Map.entry("POST /internal/test-jobs/{jobId}/alive", Set.of(PipelineIdentity.TESTER)),
            Map.entry("POST /internal/test-jobs/{jobId}/result", Set.of(PipelineIdentity.TESTER)),
            Map.entry("POST /internal/test-jobs/{jobId}/failed", Set.of(PipelineIdentity.TESTER)));
    JavaClasses classes =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.psc.core");
    Map<String, Set<PipelineIdentity>> actual = new HashMap<>();
    for (var javaClass : classes) {
      for (JavaMethod javaMethod : javaClass.getMethods()) {
        if (!javaMethod.isAnnotatedWith(PipelineAuthz.class)) {
          continue;
        }
        Method method = javaMethod.reflect();
        assertThat(method.getAnnotation(Authz.class)).as(method.toString()).isNull();
        RequestMapping type =
            AnnotatedElementUtils.findMergedAnnotation(
                method.getDeclaringClass(), RequestMapping.class);
        RequestMapping mapping =
            AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
        String path = type.path()[0] + mapping.path()[0];
        assertThat(path).startsWith("/internal/");
        assertThat(mapping.method()).hasSize(1);
        actual.put(
            mapping.method()[0].name() + " " + path,
            Set.of(method.getAnnotation(PipelineAuthz.class).identities()));
      }
    }
    assertThat(actual).isEqualTo(expected);
    // Not part of the public API description.
    for (Iterator<String> it = OpenApiSchemas.root().path("paths").propertyNames().iterator();
        it.hasNext(); ) {
      assertThat(it.next()).doesNotStartWith("/internal");
    }
  }

  /**
   * The agent tool carve-out (1.6a, INTERNAL_TOOL_CONTRACTS.md): exactly one {@link
   * com.psc.core.shared.security.AgentToolAuthz} operation, {@code POST /internal/tools/{name}},
   * without {@link Authz} or {@link PipelineAuthz}, and absent from the public OpenAPI.
   */
  @Test
  void agentToolOperationIsInternalAndSingle() {
    JavaClasses classes =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.psc.core");
    List<String> found = new ArrayList<>();
    for (var javaClass : classes) {
      for (JavaMethod javaMethod : javaClass.getMethods()) {
        if (!javaMethod.isAnnotatedWith(com.psc.core.shared.security.AgentToolAuthz.class)) {
          continue;
        }
        Method method = javaMethod.reflect();
        assertThat(method.getAnnotation(Authz.class)).isNull();
        assertThat(method.getAnnotation(PipelineAuthz.class)).isNull();
        RequestMapping type =
            AnnotatedElementUtils.findMergedAnnotation(
                method.getDeclaringClass(), RequestMapping.class);
        RequestMapping mapping =
            AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
        found.add(mapping.method()[0].name() + " " + type.path()[0] + mapping.path()[0]);
      }
    }
    assertThat(found).containsExactly("POST /internal/tools/{name}");
  }

  @Test
  void everyMatrixEntryExistsInOpenApi() {
    List<String> actions = operations().values().stream().map(Operation::action).toList();
    for (Action action : Action.values()) {
      assertThat(actions).as(action.operation()).contains(action.operation());
    }
  }

  /**
   * Every handler of a {@code stepUp: true} operation reaches {@code StepUpVerifier.verify} through
   * platform code (bounded call-graph search), so no step-up operation can skip verification.
   */
  @Test
  void everyStepUpHandlerReachesTheVerifier() {
    JavaClasses classes =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.psc.core");
    List<String> missing = new ArrayList<>();
    int checked = 0;
    for (var javaClass : classes) {
      for (JavaMethod method : javaClass.getMethods()) {
        if (!method.isAnnotatedWith(Authz.class)) {
          continue;
        }
        String action = method.getAnnotationOfType(Authz.class).value();
        boolean stepUp =
            Action.byOperation(action).map(Action::stepUp).orElse(false)
                || com.psc.core.identityaccess.internal.stepup.StepUpChallenges.CONDITIONAL
                    .contains(action);
        if (!stepUp) {
          continue;
        }
        checked++;
        if (!reachesVerifier(method, 0, new java.util.HashSet<>())) {
          missing.add(javaClass.getSimpleName() + "." + method.getName() + " (" + action + ")");
        }
      }
    }
    assertThat(checked).as("stepUp and conditional step-up handlers").isGreaterThanOrEqualTo(10);
    assertThat(missing).isEmpty();
  }

  /** The public StepUp API has exactly one implementation, and it reaches the verifier. */
  @Test
  void publicStepUpApiReachesTheVerifier() {
    JavaClasses classes =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.psc.core");
    List<com.tngtech.archunit.core.domain.JavaClass> implementations =
        classes.stream()
            .filter(c -> !c.isInterface())
            .filter(c -> c.isAssignableTo(com.psc.core.identityaccess.StepUp.class))
            .toList();
    assertThat(implementations).hasSize(1);
    JavaMethod verify =
        implementations.get(0).getMethods().stream()
            .filter(m -> "verify".equals(m.getName()))
            .findFirst()
            .orElseThrow();
    assertThat(reachesVerifierDirectly(verify)).isTrue();
  }

  /** The operator step-up API's implementation runs the shared WebAuthn assertion checks. */
  @Test
  void operatorStepUpApiRunsTheAssertionChecks() {
    JavaClasses classes =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.psc.core");
    List<com.tngtech.archunit.core.domain.JavaClass> implementations =
        classes.stream()
            .filter(c -> !c.isInterface())
            .filter(c -> c.isAssignableTo(com.psc.core.identityaccess.OperatorStepUp.class))
            .toList();
    assertThat(implementations).hasSize(1);
    JavaMethod verify =
        implementations.get(0).getMethods().stream()
            .filter(m -> "verify".equals(m.getName()))
            .findFirst()
            .orElseThrow();
    assertThat(
            verify.getCallsFromSelf().stream()
                .anyMatch(c ->
                    c.getTargetOwner().getName().endsWith(".WebAuthnChecks")
                        && "verifyAssertion".equals(c.getName())))
        .isTrue();
  }

  private static boolean reachesVerifierDirectly(JavaMethod method) {
    return method.getCallsFromSelf().stream()
        .anyMatch(c ->
            c.getTargetOwner().getName().endsWith(".StepUpVerifier")
                && "verify".equals(c.getName()));
  }

  private static boolean reachesVerifier(
      com.tngtech.archunit.core.domain.JavaCodeUnit unit, int depth, java.util.Set<String> seen) {
    if (depth > 4 || !seen.add(unit.getFullName())) {
      return false;
    }
    for (var call : unit.getCallsFromSelf()) {
      String owner = call.getTargetOwner().getName();
      if (owner.endsWith(".StepUpVerifier") && "verify".equals(call.getName())) {
        return true;
      }
      // The public StepUp APIs (for other modules); their implementations are checked below.
      if ((owner.equals("com.psc.core.identityaccess.StepUp")
              || owner.equals("com.psc.core.identityaccess.OperatorStepUp"))
          && "verify".equals(call.getName())) {
        return true;
      }
      if (owner.startsWith("com.psc.core")) {
        var target = call.getTarget().resolveMember();
        if (target.isPresent()
            && target.get() instanceof com.tngtech.archunit.core.domain.JavaCodeUnit codeUnit
            && reachesVerifier(codeUnit, depth + 1, seen)) {
          return true;
        }
      }
    }
    return false;
  }
}
