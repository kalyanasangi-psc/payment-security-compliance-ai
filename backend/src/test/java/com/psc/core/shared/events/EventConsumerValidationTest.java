package com.psc.core.shared.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Consumer names become queue and ledger names; the transport stays local until SQS exists. */
class EventConsumerValidationTest {

  private static EventConsumer consumer(String name, Set<String> types) {
    return new EventConsumer() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public Set<String> eventTypes() {
        return types;
      }

      @Override
      public void handle(EventEnvelope event) {}
    };
  }

  @Test
  void wellFormedUniqueConsumersAreAccepted() {
    LocalQueuePublisher.validate(
        List.of(
            consumer("notifications", Set.of("review.created")),
            consumer("reassessment.triggers", Set.of("evidence.updated"))));
  }

  @Test
  void malformedDuplicateOrEmptyConsumersAreRefused() {
    for (String bad : new String[] {"Upper", "9starts", "has space", "x".repeat(64), ""}) {
      assertThatThrownBy(
              () -> LocalQueuePublisher.validate(List.of(consumer(bad, Set.of("review.created")))))
          .as(bad)
          .isInstanceOf(IllegalStateException.class);
    }
    assertThatThrownBy(() ->
            LocalQueuePublisher.validate(
                List.of(
                    consumer("same", Set.of("review.created")),
                    consumer("same", Set.of("review.decided")))))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> LocalQueuePublisher.validate(List.of(consumer("empty", Set.of()))))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void onlyTheLocalTransportIsAccepted() {
    assertThatThrownBy(() -> new LocalQueuePublisher(null, List.of(), null, "sqs"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("local");
  }

  @Test
  void backoffGrowsAndIsBounded() {
    assertThat(EventDispatcher.backoffSeconds(1)).isEqualTo(2);
    assertThat(EventDispatcher.backoffSeconds(2)).isEqualTo(4);
    assertThat(EventDispatcher.backoffSeconds(4)).isEqualTo(16);
    assertThat(EventDispatcher.backoffSeconds(9)).isEqualTo(16);
  }
}
