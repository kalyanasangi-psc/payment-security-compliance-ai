package com.psc.core.discovery;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * Chat and customer facts for the agent-run module. Reads and writes only the given version, in the
 * caller's transaction and tenant. Nothing recorded here is confirmed: a person does that.
 */
public interface Discovery {

  /** A question of the pack; {@code type} is {@code boolean} or {@code integer}. */
  record Question(String fact, String type, String text) {}

  /**
   * How far a fact is known.
   *
   * @param state {@code missing}, {@code to_confirm}, {@code confirmed}, {@code unknown} or {@code
   *     contradiction}
   * @param value only of a confirmed fact, otherwise null
   */
  record Fact(String fact, String state, JsonNode value) {}

  /**
   * A component people named.
   *
   * @param scopeResult what the scope rules say of its confirmed facts: {@code in_scope}, {@code
   *     investigate} or {@code undetermined}
   */
  record Component(String name, String scopeResult, List<Fact> facts) {

    public Component {
      facts = List.copyOf(facts);
    }
  }

  /** {@code componentsQuestion} is null for a pack that asks nothing about components. */
  record Overview(
      List<Question> questions,
      String componentsQuestion,
      List<Fact> environment,
      List<Component> components) {

    public Overview {
      questions = List.copyOf(questions);
      environment = List.copyOf(environment);
      components = List.copyOf(components);
    }
  }

  /** A message; {@code fact} and {@code component} only for a question the assistant asked. */
  record Message(UUID messageId, String role, String text, String fact, String component) {}

  /** {@code more}: earlier messages were left out. */
  record Messages(List<Message> messages, boolean more) {

    public Messages {
      messages = List.copyOf(messages);
    }
  }

  /**
   * What the AI read somewhere. The words were found in the source by the caller for evidence, and
   * are checked here for a message.
   *
   * @param value null when the customer said that they do not know
   */
  record Inference(
      String fact,
      String component,
      JsonNode value,
      UUID messageId,
      UUID evidenceVersionId,
      Integer page,
      String quote) {}

  Overview overview(VersionContext version);

  Messages messages(VersionContext version);

  /** False when this brings nothing new, for example what a person has already decided. */
  boolean infer(VersionContext version, UUID runId, Inference inference);

  /** Refuses unless a person wrote all these words in this message of the version. */
  void requireWritten(VersionContext version, UUID messageId, List<String> quotes);

  /** Asks in the words of the pack, once; returns the first question if it was asked before. */
  UUID ask(VersionContext version, UUID runId, String fact, String component);

  /** Posts text that the caller has checked as AI text (ADR-0029). */
  UUID post(VersionContext version, UUID runId, String text);
}
