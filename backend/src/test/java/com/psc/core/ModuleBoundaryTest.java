package com.psc.core;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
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
