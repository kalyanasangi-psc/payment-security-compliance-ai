package com.psc.core;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Module boundaries of the modular monolith (ADR-0001, ADR-0021). */
@AnalyzeClasses(packages = "com.psc.core", importOptions = ImportOption.DoNotIncludeTests.class)
class ModuleBoundaryTest {

  private static final Pattern MODULE = Pattern.compile("^com\\.psc\\.core\\.([a-z]+)(\\..*)?$");
  private static final Pattern INTERNAL =
      Pattern.compile("^com\\.psc\\.core\\.([a-z]+)\\.internal(\\..*)?$");

  /** A class may use another module only through that module's public (non-internal) API. */
  @ArchTest
  static final ArchRule noAccessToOtherModulesInternals =
      classes()
          .that()
          .resideInAPackage("com.psc.core..")
          .should(notDependOnOtherModulesInternals())
          .because("module internals are not part of a module's API (ADR-0001)");

  /** Platform services never spawn processes (CLAUDE.md section 6). */
  @ArchTest
  static final ArchRule noProcessExecution =
      noClasses()
          .should()
          .callMethod(Runtime.class, "exec", String.class)
          .orShould()
          .callConstructor(ProcessBuilder.class, String[].class)
          .orShould()
          .callConstructor(ProcessBuilder.class, List.class);

  /**
   * AWS is called only by the adapters listed here (ADR-0017 amendments 5 and 6, ADR-0024 rev 6).
   */
  @ArchTest
  static final ArchRule onlyAdaptersUseTheAwsLibrary =
      noClasses()
          .that()
          .haveNameNotMatching(
              "com\\.psc\\.core\\."
                  + "(audit\\.internal\\.merkle\\.(S3AnchorStore|AnchorStores)"
                  + "|shared\\.persistence\\.(AwsDatabase|AwsWorkload|MasterPassword))(\\$.*)?")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("software.amazon.awssdk..")
          .because("each use of AWS is a reviewed adapter with its own role");

  /** Only persistence packages touch JDBC; everything else goes through repositories. */
  @ArchTest
  static final ArchRule jdbcOnlyInPersistencePackages =
      noClasses()
          .that()
          .resideOutsideOfPackage("..persistence..")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("org.springframework.jdbc.core.simple.JdbcClient")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("org.springframework.jdbc.core.JdbcTemplate")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName(
              "org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("javax.sql.DataSource")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.shared.persistence.TenantJdbc")
          .because("tenant context is applied by the transaction manager (ADR-0021)");

  /** Only identity-access binds a tenant context (from the server-side session). */
  @ArchTest
  static final ArchRule onlyIdentityAccessBindsTenantContext =
      noClasses()
          .that()
          .resideOutsideOfPackages(
              "com.psc.core.identityaccess.internal..", "com.psc.core.shared.security..")
          .should()
          .callMethodWhere(
              com.tngtech.archunit.base.DescribedPredicate.describe(
                  "binds a TenantContext",
                  call ->
                      call.getTargetOwner()
                              .isEquivalentTo(
                                  com.psc.core.shared.security.TenantContextHolder.class)
                          && List.of("bind", "callAs", "callForAbsent", "callInTenant")
                              .contains(call.getName())))
          .because("tenant context comes only from authenticated sessions (ADR-0008)");

  /**
   * Only the evidence, connections and testing modules' internals and the event dispatcher use the
   * system binding (ADR-0010 amendment 2; V21): it binds a tenant taken from an upload or
   * queued-event row, with no user and no roles.
   */
  @ArchTest
  static final ArchRule onlyPipelineAdaptersUseTheSystemContext =
      noClasses()
          .that()
          .resideOutsideOfPackages(
              "com.psc.core.evidence.internal..",
              "com.psc.core.connections.internal..",
              "com.psc.core.testing.internal..")
          .and()
          .doNotHaveFullyQualifiedName("com.psc.core.shared.events.EventDispatcher")
          .and()
          .doNotHaveFullyQualifiedName("com.psc.core.shared.security.SystemContext")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.shared.security.SystemContext")
          .because("system bindings take the tenant from a server-side record (ADR-0010 am. 2)");

  /** The relay's own database role (V22) is reached only by the event queue's persistence. */
  @ArchTest
  static final ArchRule onlyTheEventQueueUsesTheEventsDatabase =
      noClasses()
          .that()
          .doNotHaveFullyQualifiedName("com.psc.core.shared.events.persistence.EventQueueStore")
          .and()
          .doNotHaveFullyQualifiedName("com.psc.core.shared.persistence.EventMessageTenants")
          .and()
          .doNotHaveFullyQualifiedName("com.psc.core.shared.persistence.EventsDatabase")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.shared.persistence.EventsDatabase")
          .because("psc_events runs the relay and queue functions only (V22)");

  /**
   * The cross-tenant queued-event tenant lookup (V21) is reached only through the system binding.
   */
  @ArchTest
  static final ArchRule onlySystemContextLooksUpEventMessageTenants =
      noClasses()
          .that()
          .doNotHaveFullyQualifiedName("com.psc.core.shared.security.SystemContext")
          .and()
          .doNotHaveFullyQualifiedName("com.psc.core.shared.persistence.EventMessageTenants")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.shared.persistence.EventMessageTenants")
          .because("event_message_tenant is the only cross-tenant read for event consumers");

  /** The tenant of a collection job (V35) is looked up only by the system binding. */
  @ArchTest
  static final ArchRule onlySystemContextLooksUpCollectionJobTenants =
      noClasses()
          .that()
          .doNotHaveFullyQualifiedName("com.psc.core.shared.security.SystemContext")
          .and()
          .doNotHaveFullyQualifiedName("com.psc.core.shared.persistence.CollectionJobTenants")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.shared.persistence.CollectionJobTenants")
          .because("collection_job_tenant needs the job's lease");

  /** The tenant of a security test (V38) is looked up only by the system binding. */
  @ArchTest
  static final ArchRule onlySystemContextLooksUpTestJobTenants =
      noClasses()
          .that()
          .doNotHaveFullyQualifiedName("com.psc.core.shared.security.SystemContext")
          .and()
          .doNotHaveFullyQualifiedName("com.psc.core.shared.persistence.TestJobTenants")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.shared.persistence.TestJobTenants")
          .because("test_job_tenant needs the job's lease");

  /** The cross-tenant upload lookup is reached only through the system binding. */
  @ArchTest
  static final ArchRule onlySystemContextLooksUpUploadTenants =
      noClasses()
          .that()
          .doNotHaveFullyQualifiedName("com.psc.core.shared.security.SystemContext")
          .and()
          .doNotHaveFullyQualifiedName("com.psc.core.shared.persistence.UploadTenants")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.shared.persistence.UploadTenants")
          .because("evidence_upload_tenant is the only cross-tenant evidence read");

  /**
   * The pipeline intake is called only from the evidence module (its 1.5c HTTP adapter will live in
   * {@code evidence.internal}), review 1.5b L1.
   */
  @ArchTest
  static final ArchRule onlyTheEvidenceModuleCallsTheIntake =
      noClasses()
          .that()
          .resideOutsideOfPackages("com.psc.core.evidence..")
          .should()
          .dependOnClassesThat()
          .haveNameMatching("com\\.psc\\.core\\.evidence\\.EvidenceIntake(\\$.*)?")
          .because("only the evidence pipeline reports stage results (ADR-0010 amendment 2)");

  /** Core-sourced status writes are used only by the evidence and transition modules (L1). */
  @ArchTest
  static final ArchRule onlyEvidenceAndTransitionUseCoreTransitions =
      noClasses()
          .that()
          .resideOutsideOfPackages("com.psc.core.evidence..", "com.psc.core.transition..")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.transition.CoreTransitions")
          .because("Core-only dimensions are written for recorded evidence only (G14)");

  /** The testing status follows the plans and permissions of the testing module. */
  @ArchTest
  static final ArchRule onlyTestingAndTransitionUseTestingTransitions =
      noClasses()
          .that()
          .resideOutsideOfPackages("com.psc.core.testing..", "com.psc.core.transition..")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.transition.TestingTransitions")
          .because("whether a test was done is recorded by Core only (G14)");

  /** The remediation status moves with a measure, so only the findings module uses its writes. */
  @ArchTest
  static final ArchRule onlyFindingsAndTransitionUseMeasureTransitions =
      noClasses()
          .that()
          .resideOutsideOfPackages("com.psc.core.findings..", "com.psc.core.transition..")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.transition.MeasureTransitions")
          .because("a fix is tracked by exactly one measure (ADR-0025 amendment 3)");

  /**
   * Every request mapping declares its authorization: an x-authz action, or (the internal pipeline
   * carve-out, 1.5c) the pipeline identities allowed to call it.
   */
  @ArchTest
  static final ArchRule everyEndpointDeclaresAuthz =
      methods()
          .that()
          .areMetaAnnotatedWith(org.springframework.web.bind.annotation.RequestMapping.class)
          .should()
          .beAnnotatedWith(com.psc.core.shared.security.Authz.class)
          .orShould()
          .beAnnotatedWith(com.psc.core.shared.security.PipelineAuthz.class)
          .orShould()
          .beAnnotatedWith(com.psc.core.shared.security.AgentToolAuthz.class);

  /**
   * The pipeline carve-out is narrow: only the evidence module's internal intake adapter and the
   * sweeper's controller (ADR-0010 amendment 10) declare pipeline operations, and never together
   * with a user-facing {@code @Authz} action.
   */
  @ArchTest
  static final ArchRule pipelineOperationsOnlyInTheEvidenceAdapters =
      methods()
          .that()
          .areAnnotatedWith(com.psc.core.shared.security.PipelineAuthz.class)
          .should()
          .beDeclaredInClassesThat()
          .haveNameMatching(
              "com\\.psc\\.core\\.(evidence\\.internal\\.Pipeline(Intake|Cleanup)"
                  + "|connections\\.internal\\.PipelineCollection|testing\\.internal\\.PipelineTest)Controller")
          .andShould()
          .notBeAnnotatedWith(com.psc.core.shared.security.Authz.class)
          .because("internal pipeline endpoints are an explicit, reviewed carve-out (1.5c)");

  /**
   * The agent tool carve-out (1.6a) is narrow too: only the agent-run module's tool controller
   * declares it, never together with {@code @Authz} or {@code @PipelineAuthz}.
   */
  @ArchTest
  static final ArchRule agentToolOperationsOnlyInTheToolController =
      methods()
          .that()
          .areAnnotatedWith(com.psc.core.shared.security.AgentToolAuthz.class)
          .should()
          .beDeclaredInClassesThat()
          .haveFullyQualifiedName("com.psc.core.agentrun.internal.ToolController")
          .andShould()
          .notBeAnnotatedWith(com.psc.core.shared.security.Authz.class)
          .andShould()
          .notBeAnnotatedWith(com.psc.core.shared.security.PipelineAuthz.class)
          .because("internal tool endpoints are an explicit, reviewed carve-out (1.6a)");

  /**
   * Request-scoped tenant bindings inside identity-access come from exactly two places: the session
   * filter and, for internal tool calls, the OBO authentication after the token, its certificate
   * binding and the principal's membership were verified (1.6a).
   */
  @ArchTest
  static final ArchRule onlySessionAndOboFiltersBindARequestTenant =
      noClasses()
          .that()
          .doNotHaveFullyQualifiedName("com.psc.core.identityaccess.internal.TenantContextFilter")
          .and()
          .doNotHaveFullyQualifiedName(
              "com.psc.core.identityaccess.internal.listener.ToolSecurityConfig$ToolAuthentication")
          .should()
          .callMethod(
              com.psc.core.shared.security.TenantContextHolder.class,
              "bind",
              com.psc.core.shared.security.TenantContext.class)
          .because("only verified sessions and OBO tokens bind a request's tenant (ADR-0018)");

  /** Only the agent-run module mints OBO tokens (identity-access implements the port). */
  @ArchTest
  static final ArchRule onlyAgentRunMintsOboTokens =
      noClasses()
          .that()
          .resideOutsideOfPackages("com.psc.core.agentrun..", "com.psc.core.identityaccess..")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.identityaccess.OboIssuer")
          .because("tokens are minted on run start, resume and refresh only (ADR-0018 rev 3)");

  /** AI-sourced proposals and agent evidence reads are used only by the agent-run module. */
  @ArchTest
  static final ArchRule onlyAgentRunUsesTheAiApis =
      noClasses()
          .that()
          .resideOutsideOfPackages(
              "com.psc.core.agentrun..",
              "com.psc.core.transition..",
              "com.psc.core.assessment..",
              "com.psc.core.evidence..",
              "com.psc.core.discovery..")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.transition.AiProposals")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.discovery.Discovery")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.assessment.ScopeProposals")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.evidence.EvidenceRecords")
          .because("source ai is set only for calls made under a verified OBO token (1.6a)");

  /**
   * Work without a signed-in person, and AI runs nobody started by hand: only in an assessment a
   * person had Core lead.
   */
  @ArchTest
  static final ArchRule onlyTheOrchestrationWorksForAnAbsentPerson =
      noClasses()
          .that()
          .resideOutsideOfPackage("com.psc.core.orchestration..")
          .and()
          .resideOutsideOfPackage("com.psc.core.identityaccess..")
          .and()
          .haveNameNotMatching("com\\.psc\\.core\\.agentrun\\.LedRuns(\\$.*)?")
          .and()
          .resideOutsideOfPackages("com.psc.core.agentrun.internal..")
          .and()
          .doNotHaveFullyQualifiedName("com.psc.core.assessment.internal.LedSteps")
          .and()
          .doNotHaveFullyQualifiedName("com.psc.core.evidence.internal.PlannedRequestsService")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.identityaccess.PersonInAbsence")
          .orShould()
          .dependOnClassesThat()
          .haveNameMatching("com\\.psc\\.core\\.agentrun\\.LedRuns.*")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.assessment.AssessmentSteps")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("com.psc.core.evidence.PlannedRequests")
          .because("Core acts for a person only where they switched that on (ADR-0025 am. 9)");

  private static ArchCondition<JavaClass> notDependOnOtherModulesInternals() {
    return new ArchCondition<>("not depend on another module's internal package") {
      @Override
      public void check(JavaClass source, ConditionEvents events) {
        Optional<String> own = moduleOf(source.getPackageName(), MODULE);
        for (Dependency dependency : source.getDirectDependenciesFromSelf()) {
          Optional<String> target =
              moduleOf(dependency.getTargetClass().getPackageName(), INTERNAL);
          if (target.isPresent() && !target.equals(own)) {
            events.add(SimpleConditionEvent.violated(dependency, dependency.getDescription()));
          }
        }
      }
    };
  }

  private static Optional<String> moduleOf(String packageName, Pattern pattern) {
    Matcher m = pattern.matcher(packageName);
    return m.matches() ? Optional.of(m.group(1)) : Optional.empty();
  }
}
