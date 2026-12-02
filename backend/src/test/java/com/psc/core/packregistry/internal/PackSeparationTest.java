package com.psc.core.packregistry.internal;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Pack separation of duties on namespaced principals (ADR-0033 amendment 1, review 1.3c M5). */
class PackSeparationTest {

  private static void refused(Set<String> principals, Set<String> operator, String code) {
    assertThatThrownBy(() -> PackOperator.requireSeparation(principals, List.of(operator)))
        .extracting(e -> ((OperatorException) e).code())
        .isEqualTo(code);
  }

  @Test
  void principalsThatCannotBeComparedFailClosed() {
    Set<String> operator = Set.of("workforce:op-1", "email:op@ops.example.test");
    // A version installed before the namespaced format (stored, un-namespaced principals).
    refused(Set.of("unverifiable:alice@corp.com"), operator, "SOD_UNVERIFIABLE");
    refused(Set.of(), operator, "SOD_UNVERIFIABLE");
  }

  @Test
  void eachPrincipalKindNeedsAnIdentityOfThatKind() {
    Set<String> principals = Set.of("workforce:author-1", "email:reviewer@packs.example.test");
    refused(principals, Set.of("email:op@ops.example.test"), "SOD_UNVERIFIABLE");
    refused(principals, Set.of("workforce:op-1"), "SOD_UNVERIFIABLE");
    assertThatCode(() ->
            PackOperator.requireSeparation(
                principals, List.of(Set.of("workforce:op-1", "email:op@ops.example.test"))))
        .doesNotThrowAnyException();
  }

  @Test
  void matchesAreCanonicalAndPerOperator() {
    Set<String> principals = Set.of("workforce:Author-1", "email:reviewer@packs.example.test");
    refused(
        principals, Set.of("workforce:op-1", "EMAIL:Reviewer@Packs.Example.Test"), "SOD_VIOLATION");
    refused(principals, Set.of("workforce:Author-1", "email:x@ops.example.test"), "SOD_VIOLATION");
    // Subjects are exact: a different case is a different subject.
    assertThatCode(() ->
            PackOperator.requireSeparation(
                principals, List.of(Set.of("workforce:author-1", "email:x@ops.example.test"))))
        .doesNotThrowAnyException();
    // One operator's e-mail never covers another operator without one.
    assertThatThrownBy(() ->
            PackOperator.requireSeparation(
                principals,
                List.of(
                    Set.of("workforce:op-1", "email:x@ops.example.test"),
                    Set.of("workforce:op-2"))))
        .extracting(e -> ((OperatorException) e).code())
        .isEqualTo("SOD_UNVERIFIABLE");
  }
}
