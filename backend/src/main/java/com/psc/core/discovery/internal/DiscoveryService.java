package com.psc.core.discovery.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.discovery.Discovery;
import com.psc.core.discovery.internal.FactStates.Known;
import com.psc.core.discovery.internal.persistence.DiscoveryStore;
import com.psc.core.discovery.internal.persistence.DiscoveryStore.FactRow;
import com.psc.core.discovery.internal.persistence.DiscoveryStore.MessageRow;
import com.psc.core.discovery.internal.persistence.DiscoveryStore.NewFact;
import com.psc.core.discovery.internal.persistence.DiscoveryStore.NewMessage;
import com.psc.core.identityaccess.Members;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.text.Quotes;
import com.psc.core.shared.text.VisibleText;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.Guardrails;
import com.psc.core.transition.RulePreviews;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/** Chat and customer facts, for people and, through {@link Discovery}, for AI runs. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class DiscoveryService implements Discovery {

  /** {@code text} is null when it cannot be read any more. */
  record MessageView(
      UUID messageId,
      String role,
      String text,
      String fact,
      String component,
      String writtenBy,
      boolean writtenByMe,
      String createdAt) {}

  /** {@code more}: earlier messages are not shown. */
  record ChatView(List<MessageView> messages, boolean more) {

    ChatView {
      messages = List.copyOf(messages);
    }
  }

  record Posted(UUID messageId, String dlpOutcome) {}

  /** No passage of a chat: the answer is stored for repeated requests. */
  record Recorded(UUID factId, String fact, String component, String state) {}

  /** A value on the table and where it comes from. */
  record CandidateView(
      JsonNode value,
      String label,
      String recordedBy,
      boolean recordedByMe,
      UUID messageId,
      UUID evidenceId,
      Integer page,
      String quote,
      String recordedAt) {}

  record FactView(
      String fact,
      String type,
      String question,
      String state,
      JsonNode value,
      List<CandidateView> candidates) {

    FactView {
      candidates = List.copyOf(candidates);
    }
  }

  record ComponentView(String component, String scopeResult, List<FactView> facts) {

    ComponentView {
      facts = List.copyOf(facts);
    }
  }

  record FactsView(
      String componentsQuestion,
      List<Question> componentQuestions,
      List<FactView> environment,
      List<ComponentView> components) {

    FactsView {
      componentQuestions = List.copyOf(componentQuestions);
      environment = List.copyOf(environment);
      components = List.copyOf(components);
    }
  }

  static final int MAX_TEXT = 8000;
  static final int MAX_COMPONENTS = 50;

  /** The AI stops here: nobody can remove a component, and people need room for theirs. */
  static final int MAX_NAMED_BY_AI = 25;

  static final long MAX_MESSAGES = 1000;
  static final int MAX_FACTS = 5000;

  /** The AI stops here, so that people can still correct what is wrong. */
  static final int MAX_INFERRED = 2500;

  private static final int SHOWN = 200;
  private static final int FOR_AGENT = 100;

  /** Characters for an agent's page of the chat, well inside the tool response limit. */
  private static final int AGENT_CHARACTERS = 12_000;

  /** Nine digits: too few for a card number, which must not be stored (V31 checks it too). */
  private static final long MAX_NUMBER = 999_999_999;

  private static final String COMPONENTS = "components";
  private static final Pattern COMPONENT_NAME =
      Pattern.compile("^(?![Aa][Rr][Nn]:)[A-Za-z0-9](?:[A-Za-z0-9 ._:-]{0,126}[A-Za-z0-9._:-])?$");

  private final DiscoveryStore store;
  private final ChatTexts texts;
  private final PackCatalogue catalogue;
  private final VersionLookup versions;
  private final RulePreviews rules;
  private final Guardrails guardrails;
  private final Members members;
  private final AuditLog audit;

  DiscoveryService(
      DiscoveryStore store,
      ChatTexts texts,
      PackCatalogue catalogue,
      VersionLookup versions,
      RulePreviews rules,
      Guardrails guardrails,
      Members members,
      AuditLog audit) {
    this.store = store;
    this.texts = texts;
    this.catalogue = catalogue;
    this.versions = versions;
    this.rules = rules;
    this.guardrails = guardrails;
    this.members = members;
    this.audit = audit;
  }

  // ---------- People ----------

  ChatView chat(UUID assessmentId) {
    VersionContext version = visible(assessmentId);
    UUID me = me();
    List<MessageRow> rows = store.latest(version.versionId(), SHOWN + 1);
    boolean more = rows.size() > SHOWN;
    rows = rows.subList(0, Math.min(rows.size(), SHOWN)).reversed();
    Set<UUID> people = new HashSet<>();
    rows.stream().map(MessageRow::authorId).filter(a -> a != null).forEach(people::add);
    Map<UUID, String> emails = members.emails(people);
    return new ChatView(
        rows.stream()
            .map(r ->
                new MessageView(
                    r.id(),
                    r.role(),
                    texts.open(r.id(), r.body()).orElse(null),
                    r.fact(),
                    r.component(),
                    r.authorId() == null ? null : emails.get(r.authorId()),
                    me.equals(r.authorId()),
                    r.createdAt().toInstant().toString()))
            .toList(),
        more);
  }

  /** What of a person's text may be kept: nothing of the rest is stored, not even a hash of it. */
  record Kept(String text, String dlpOutcome) {}

  static Kept keep(String text) {
    String visible = VisibleText.of(text).strip();
    if (visible.isEmpty() || visible.length() > MAX_TEXT) {
      throw ApiException.badRequest("INVALID_REQUEST", "Write between 1 and 8000 characters");
    }
    String kept = withoutSecrets(visible);
    return new Kept(kept, kept.equals(visible) ? "clean" : "redacted");
  }

  private static String withoutSecrets(String text) {
    return DlpRuleset.packaged().chat(text);
  }

  Posted write(UUID assessmentId, Kept message) {
    VersionContext version = visible(assessmentId);
    requireOpen(version);
    requireRoom(version);
    UUID id = UUID.randomUUID();
    store.insert(
        new NewMessage(
            id,
            version.versionId(),
            null,
            null,
            texts.seal(id, message.text()),
            message.dlpOutcome(),
            me(),
            null));
    audit.record(
        "postChatMessage",
        AuditOutcome.SUCCESS,
        "assessment_version",
        version.versionId().toString(),
        Map.of("messageId", id.toString(), "dlpOutcome", message.dlpOutcome()));
    return new Posted(id, message.dlpOutcome());
  }

  FactsView facts(UUID assessmentId) {
    VersionContext version = visible(assessmentId);
    Asked asked = asked(version);
    List<FactRow> all = store.facts(version.versionId());
    Set<UUID> people = new HashSet<>();
    all.stream().map(FactRow::recordedBy).filter(p -> p != null).forEach(people::add);
    Map<UUID, String> emails = members.emails(people);
    Map<String, String> scope = rules.scopeOf(version, components(all));
    return new FactsView(
        asked.componentsQuestion(),
        asked.component(),
        asked.environment().stream().map(q -> view(q, null, all, emails)).toList(),
        components(all).stream()
            .map(c ->
                new ComponentView(
                    c,
                    scope.get(c),
                    asked.component().stream().map(q -> view(q, c, all, emails)).toList()))
            .toList());
  }

  /** What a person says counts from now on; without a value they say that they do not know. */
  Recorded record(UUID assessmentId, String fact, String component, JsonNode value) {
    VersionContext version = visible(assessmentId);
    requireOpenForFacts(version);
    Question question = question(version, fact);
    requireValue(question, value);
    List<FactRow> all = store.facts(version.versionId());
    String name = componentOf(fact, component, all, MAX_COMPONENTS);
    List<FactRow> before = ConfirmedFacts.rows(all, fact, name);
    Optional<FactRow> last = FactStates.lastOfPerson(before);
    Known known = FactStates.of(before);
    if (last.isPresent()
        && me().equals(last.get().recordedBy())
        && Objects.equals(value, last.get().value())
        && Set.of(FactStates.CONFIRMED, FactStates.UNKNOWN).contains(known.state())) {
      return new Recorded(last.get().id(), fact, name, known.state()); // said before, still so
    }
    requireRoom(all, MAX_FACTS);
    UUID id = UUID.randomUUID();
    store.insert(
        new NewFact(
            id, version.versionId(), fact, name, value, me(), null, null, null, null, null));
    Map<String, String> details = new LinkedHashMap<>();
    details.put("factId", id.toString());
    details.put("fact", fact);
    if (name != null) {
      details.put("component", name);
    }
    details.put("label", value == null ? "unknown" : "customer_declaration");
    audit.record(
        "recordCustomerFact",
        AuditOutcome.SUCCESS,
        "assessment_version",
        version.versionId().toString(),
        details);
    List<FactRow> now = ConfirmedFacts.rows(store.facts(version.versionId()), fact, name);
    return new Recorded(id, fact, name, FactStates.of(now).state());
  }

  private FactView view(
      Question question, String component, List<FactRow> all, Map<UUID, String> emails) {
    UUID me = me();
    Known known = FactStates.of(ConfirmedFacts.rows(all, question.fact(), component));
    return new FactView(
        question.fact(),
        question.type(),
        question.text(),
        known.state(),
        known.value(),
        known.candidates().stream()
            .map(r ->
                new CandidateView(
                    r.value(),
                    r.label(),
                    r.recordedBy() == null ? null : emails.get(r.recordedBy()),
                    me.equals(r.recordedBy()),
                    r.messageId(),
                    r.evidenceId(),
                    r.page(),
                    r.quote() == null ? null : texts.open(r.id(), r.quote()).orElse(null),
                    r.createdAt().toInstant().toString()))
            .toList());
  }

  // ---------- AI runs ----------

  @Override
  public Overview overview(VersionContext version) {
    Asked asked = asked(version);
    List<FactRow> all = store.facts(version.versionId());
    List<Question> questions = new ArrayList<>(asked.environment());
    questions.addAll(asked.component());
    Map<String, String> scope = rules.scopeOf(version, components(all));
    return new Overview(
        questions,
        asked.componentsQuestion(),
        asked.environment().stream().map(q -> known(q, null, all)).toList(),
        components(all).stream()
            .map(c ->
                new Component(
                    c,
                    scope.get(c),
                    asked.component().stream().map(q -> known(q, c, all)).toList()))
            .toList());
  }

  private static Fact known(Question question, String component, List<FactRow> all) {
    Known known = FactStates.of(ConfirmedFacts.rows(all, question.fact(), component));
    return new Fact(question.fact(), known.state(), known.value());
  }

  @Override
  public Messages messages(VersionContext version) {
    List<Message> latest = new ArrayList<>();
    int characters = 0;
    List<MessageRow> rows = store.latest(version.versionId(), FOR_AGENT + 1);
    for (MessageRow row : rows) {
      Optional<String> text = texts.open(row.id(), row.body());
      if (text.isEmpty()) {
        continue;
      }
      // Messages from before a rule are not rewritten, so the AI gets them without such values.
      String cleaned = withoutSecrets(text.get());
      characters += Math.max(text.get().length(), cleaned.length()); // both the work and the answer
      if (latest.size() == FOR_AGENT || (characters > AGENT_CHARACTERS && !latest.isEmpty())) {
        return new Messages(latest.reversed(), true);
      }
      latest.add(new Message(row.id(), row.role(), cleaned, row.fact(), row.component()));
    }
    return new Messages(latest.reversed(), false);
  }

  @Override
  public boolean infer(VersionContext version, UUID runId, Inference inference) {
    requireOpenForFacts(version);
    Question question = question(version, inference.fact());
    requireValue(question, inference.value());
    List<FactRow> all = store.facts(version.versionId());
    MessageRow source = null;
    String words = null;
    if (inference.messageId() != null) {
      source = written(version, inference.messageId());
      words = words(source, inference.quote());
    }
    // A component is new only if a person named it in the chat.
    String wanted = inference.component();
    boolean named = wanted != null && words != null && Quotes.inWords(plain(words), plain(wanted));
    String component = componentOf(inference.fact(), wanted, all, named ? MAX_NAMED_BY_AI : 0);
    UUID id = UUID.randomUUID();
    FactRow row =
        new FactRow(
            Long.MAX_VALUE,
            id,
            inference.fact(),
            component,
            inference.value(),
            null,
            null,
            inference.messageId(),
            null,
            inference.evidenceVersionId(),
            inference.page(),
            null,
            source == null ? null : source.createdAt(),
            null);
    if (!FactStates.isNews(ConfirmedFacts.rows(all, inference.fact(), component), row)) {
      return false;
    }
    requireRoom(all, MAX_INFERRED);
    store.insert(
        new NewFact(
            id,
            version.versionId(),
            inference.fact(),
            component,
            inference.value(),
            null,
            runId,
            inference.messageId(),
            inference.evidenceVersionId(),
            inference.page(),
            texts.seal(id, inference.quote())));
    return true;
  }

  private MessageRow written(VersionContext version, UUID messageId) {
    return store
        .message(version.versionId(), messageId)
        .filter(m -> "person".equals(m.role()))
        .orElseThrow(ApiException::notFound);
  }

  /** The text of the message, in which the quote stands. */
  private String words(MessageRow source, String quote) {
    String words = opened(source);
    requireQuote(words, quote);
    return words;
  }

  private String opened(MessageRow source) {
    return texts.open(source.id(), source.body()).orElseThrow(ApiException::notFound);
  }

  private static void requireQuote(String words, String quote) {
    if (!VisibleText.of(quote).equals(quote) || !withoutSecrets(quote).equals(quote)) {
      throw refused("QUOTE_NOT_ALLOWED", "The quote contains data that is not allowed");
    }
    if (!Quotes.holds(words, quote)) {
      throw refused("QUOTE_NOT_FOUND", "The quoted words are not in the message");
    }
  }

  @Override
  public void requireWritten(VersionContext version, UUID messageId, List<String> quotes) {
    MessageRow source = written(version, messageId);
    String words = opened(source);
    quotes.forEach(quote -> requireQuote(words, quote));
  }

  @Override
  public UUID ask(VersionContext version, UUID runId, String fact, String component) {
    requireOpen(version);
    String name = null;
    String text;
    if (COMPONENTS.equals(fact)) {
      text = asked(version).componentsQuestion();
      if (text == null || component != null) {
        throw invalid("The compliance pack does not ask this");
      }
    } else {
      text = question(version, fact).text();
      name = componentOf(fact, component, store.facts(version.versionId()), 0);
    }
    Optional<UUID> before = store.question(version.versionId(), fact, name);
    if (before.isPresent()) {
      return before.get();
    }
    return assistant(version, runId, fact, name, text);
  }

  @Override
  public UUID post(VersionContext version, UUID runId, String text) {
    requireOpen(version);
    return assistant(version, runId, null, null, text);
  }

  private UUID assistant(
      VersionContext version, UUID runId, String fact, String component, String text) {
    requireRoom(version);
    UUID id = UUID.randomUUID();
    store.insert(
        new NewMessage(
            id, version.versionId(), fact, component, texts.seal(id, text), "clean", null, runId));
    return id;
  }

  // ---------- Helpers ----------

  /** The pack's questions, by what they are about. */
  private record Asked(
      String componentsQuestion, List<Question> environment, List<Question> component) {}

  private Asked asked(VersionContext version) {
    PackCatalogue.DiscoveryQuestions pack = catalogue.discovery(version.packVersionId());
    List<Question> environment = new ArrayList<>();
    List<Question> component = new ArrayList<>();
    for (PackCatalogue.Question q : pack.questions()) {
      (q.fact().startsWith("component.") ? component : environment)
          .add(new Question(q.fact(), q.type(), q.text()));
    }
    return new Asked(pack.componentsQuestion(), environment, component);
  }

  private Question question(VersionContext version, String fact) {
    return catalogue.discovery(version.packVersionId()).questions().stream()
        .filter(q -> q.fact().equals(fact))
        .map(q -> new Question(q.fact(), q.type(), q.text()))
        .findFirst()
        .orElseThrow(() -> invalid("The compliance pack does not ask this"));
  }

  private static void requireValue(Question question, JsonNode value) {
    if (value == null) {
      return;
    }
    boolean fits =
        "boolean".equals(question.type())
            ? value.isBoolean()
            : value.isIntegralNumber()
                && value.canConvertToLong()
                && value.longValue() >= 0
                && value.longValue() <= MAX_NUMBER;
    if (!fits) {
      throw invalid("The answer does not fit the question");
    }
  }

  /**
   * The component as it is already known, whatever the capitals; a new one only while there are
   * fewer than {@code most}. Null for a fact about the environment.
   */
  private String componentOf(String fact, String component, List<FactRow> all, int most) {
    if (!fact.startsWith("component.")) {
      if (component != null) {
        throw invalid("This question is not about a component");
      }
      return null;
    }
    if (component == null || !COMPONENT_NAME.matcher(component).matches()) {
      throw invalid("Name the component with letters, digits, spaces and . _ : - only");
    }
    List<String> known = components(all);
    for (String name : known) {
      if (name.equalsIgnoreCase(component)) {
        return name;
      }
    }
    if (most == 0) {
      throw invalid("No such component");
    }
    if (known.size() >= most) {
      throw ApiException.conflict(
          "TOO_MANY_COMPONENTS", "This assessment has reached its limit of components");
    }
    List<Map<String, String>> violations = guardrails.freeText(component);
    if (!violations.isEmpty()) {
      throw ApiException.rejected("Rejected by compliance guardrails", violations);
    }
    return component;
  }

  private static List<String> components(List<FactRow> all) {
    return all.stream().map(FactRow::component).filter(c -> c != null).distinct().sorted().toList();
  }

  private void requireRoom(VersionContext version) {
    if (store.messages(version.versionId()) >= MAX_MESSAGES) {
      throw ApiException.conflict("CHAT_FULL", "This chat has reached its limit");
    }
  }

  private static void requireRoom(List<FactRow> all, int most) {
    if (all.size() >= most) {
      throw ApiException.conflict("TOO_MANY_FACTS", "This assessment has reached its limit");
    }
  }

  private VersionContext visible(UUID assessmentId) {
    VersionContext version = versions.current(assessmentId).orElseThrow(ApiException::notFound);
    if (!TenantContextHolder.require().canAccess(version.productId(), version.assessmentId())) {
      throw ApiException.notFound();
    }
    return version;
  }

  /** Locked, so that the version cannot be closed while something is added to it. */
  private void requireOpen(VersionContext version) {
    if (versions.lockShared(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
  }

  /** Also waits for decisions that rest on facts, and makes later ones wait. */
  private void requireOpenForFacts(VersionContext version) {
    if (versions.lockForFacts(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
  }

  private static UUID me() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }

  /** For comparing words: spaces, line breaks and capitals do not matter. */
  private static String plain(String text) {
    return Quotes.oneLine(text).toLowerCase(Locale.ROOT);
  }

  private static ApiException invalid(String message) {
    return ApiException.badRequest("INVALID_REQUEST", message);
  }

  private static ApiException refused(String code, String message) {
    return ApiException.rejected(message, List.of(Map.of("code", code, "message", message)));
  }
}
