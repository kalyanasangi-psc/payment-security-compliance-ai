package com.psc.core.evidence.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.evidence.EvidenceContent;
import com.psc.core.evidence.EvidenceIntake;
import com.psc.core.evidence.EvidenceRecords;
import com.psc.core.evidence.EvidenceTexts;
import com.psc.core.evidence.internal.persistence.EvidenceStore;
import com.psc.core.evidence.internal.persistence.ReadingStore;
import com.psc.core.evidence.internal.persistence.ReadingStore.Item;
import com.psc.core.evidence.internal.persistence.ReadingStore.NewReading;
import com.psc.core.evidence.internal.persistence.ReadingStore.Reading;
import com.psc.core.evidence.internal.persistence.ReadingStore.Source;
import com.psc.core.identityaccess.Members;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.PackCatalogue.EvidenceDefinition;
import com.psc.core.packregistry.PackCatalogue.Question;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.AiSuggestions;
import com.psc.core.transition.ClosureEvidence;
import com.psc.core.transition.CoreTransitions;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Opening evidence and recording what it shows (ADR-0025 amendment 2, ADR-0010 amendment 18). A
 * person answers the questions the pack asks; the pack's rule decides whether that is enough.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class EvidenceReadingService {

  record ContentView(UUID evidenceId, int evidenceVersion, int page, int pages, String text) {}

  record QuestionView(String fact, String type, String text) {}

  record DefinitionView(
      String definitionId,
      String title,
      int validityDays,
      List<QuestionView> questions,
      List<String> acceptableSources) {

    DefinitionView {
      acceptableSources = List.copyOf(acceptableSources);
      questions = List.copyOf(questions);
    }
  }

  record ReadingView(
      String definitionId,
      JsonNode answers,
      List<String> procedureTypes,
      LocalDate evidenceDate,
      String recordedBy,
      boolean recordedByMe,
      String recordedAt,
      JsonNode collectedAnswers) {

    ReadingView {
      procedureTypes = List.copyOf(procedureTypes);
    }
  }

  /**
   * {@code source}: one of the sources of the pack's definitions; {@code counts}: false for what
   * describes the state before an accepted repair.
   */
  record ItemView(
      UUID evidenceId,
      int evidenceVersion,
      String fileName,
      String source,
      String trustLevel,
      boolean contributedByMe,
      String acceptedAt,
      boolean counts,
      boolean shared,
      List<String> definitionIds,
      List<ReadingView> readings) {

    ItemView {
      definitionIds = List.copyOf(definitionIds);
      readings = List.copyOf(readings);
    }
  }

  record RequirementEvidence(List<DefinitionView> definitions, List<ItemView> items) {

    RequirementEvidence {
      definitions = List.copyOf(definitions);
      items = List.copyOf(items);
    }
  }

  /**
   * What the product read in a collected file. {@code contradicts}: facts for which another file of
   * the requirement says something else.
   */
  record CollectedView(
      UUID evidenceId,
      int evidenceVersion,
      String definitionId,
      String provider,
      String readAt,
      List<CollectedAnswers.NotRead> notRead,
      String limits,
      Map<String, JsonNode> answers,
      List<String> contradicts) {

    CollectedView {
      notRead = List.copyOf(notRead);
      contradicts = List.copyOf(contradicts);
    }
  }

  record CollectedViews(List<CollectedView> items) {

    CollectedViews {
      items = List.copyOf(items);
    }
  }

  /** What a scanner reported; {@code findings} counts all, {@code items} are the most severe. */
  record ScanView(
      String format,
      String tool,
      String toolVersion,
      String target,
      String scannedAt,
      Boolean completed,
      Integer components,
      int findings,
      int notUnderstood,
      List<EvidenceIntake.ScanFinding> items) {

    ScanView {
      items = List.copyOf(items);
    }
  }

  record ScanViews(int evidenceVersion, List<ScanView> reports) {

    ScanViews {
      reports = List.copyOf(reports);
    }
  }

  /** What a person recorded; {@code suggestionId} if it began with a suggestion of the AI. */
  record Answers(
      int evidenceVersion,
      String definitionId,
      LocalDate evidenceDate,
      List<String> procedureTypes,
      Map<String, JsonNode> values,
      UUID suggestionId) {

    Answers {
      procedureTypes = List.copyOf(procedureTypes);
      values = Map.copyOf(values);
    }
  }

  /** Nine digits: too few for a card number, which must not be stored (V27 checks it too). */
  private static final long MAX_NUMBER = 999_999_999;

  /** Audit action of a refused reading for an AI run. */
  private static final String AGENT_READ = "getEvidenceForAgent";

  /** Files opened for the suggestions of one requirement, the newest. */
  private static final int MAX_COLLECTED = 20;

  private final Semaphore reading = new Semaphore(2);

  private final ReadingStore store;
  private final EvidenceStore records;
  private final VersionLookup versions;
  private final PackCatalogue catalogue;
  private final CoreTransitions transitions;
  private final ClosureEvidence closures;
  private final EvidenceContent content;
  private final AiSuggestions suggestions;
  private final Members members;
  private final AuditLog audit;
  private final JsonMapper json;
  private final Clock clock;

  EvidenceReadingService(
      ReadingStore store,
      EvidenceStore records,
      VersionLookup versions,
      PackCatalogue catalogue,
      CoreTransitions transitions,
      ClosureEvidence closures,
      EvidenceContent content,
      AiSuggestions suggestions,
      Members members,
      AuditLog audit,
      JsonMapper json,
      Clock clock) {
    this.store = store;
    this.records = records;
    this.versions = versions;
    this.catalogue = catalogue;
    this.transitions = transitions;
    this.closures = closures;
    this.content = content;
    this.suggestions = suggestions;
    this.members = members;
    this.audit = audit;
    this.json = json;
    this.clock = clock;
  }

  /** A page of the cleaned text. Every opening is in the audit trail, refused ones too. */
  ContentView content(UUID evidenceId, int page) {
    Source source = store.source(evidenceId).orElseThrow(ApiException::notFound);
    readable(source);
    List<String> pages = pages(source, "getEvidenceContent", true);
    if (page > pages.size()) {
      throw ApiException.notFound();
    }
    audit.record(
        "getEvidenceContent",
        AuditOutcome.SUCCESS,
        "evidence",
        evidenceId.toString(),
        Map.of(
            "evidenceVersion", String.valueOf(source.versionNo()), "page", String.valueOf(page)));
    return new ContentView(evidenceId, source.versionNo(), page, pages.size(), pages.get(page - 1));
  }

  /**
   * The evidence belongs to an assessment the person may see. Somebody limited to single
   * assessments also reads what was offered to or accepted in one of theirs, and only that: not the
   * record, its history or the assessment it comes from.
   */
  private void readable(Source source) {
    TenantContext context = TenantContextHolder.require();
    if (context.limitedToAssessments()
        && store.sharedWith(source.evidenceVersionId(), context.assessmentScope())) {
      return;
    }
    EvidenceService.visible(versions.current(source.assessmentId()).orElse(null));
  }

  /** {@link EvidenceTexts#current}: no person is involved, so nothing is audited. */
  Optional<EvidenceTexts.Text> searchable(UUID evidenceId) throws EvidenceContent.Unavailable {
    Optional<Source> found = store.source(evidenceId);
    if (found.isEmpty()) {
      return Optional.empty();
    }
    Source source = found.get();
    byte[] bytes = content.read(source.objectKey());
    List<EvidenceTexts.Piece> pieces;
    try {
      pieces = sha256(bytes).equals(source.sha256()) ? CleanedText.pieces(json, bytes) : List.of();
    } catch (IllegalArgumentException e) {
      pieces = List.of(); // it cannot be shown either
    }
    return Optional.of(
        new EvidenceTexts.Text(
            source.evidenceId(),
            source.evidenceVersionId(),
            source.assessmentId(),
            source.sha256(),
            pieces));
  }

  /** A page for an AI run; the tool call that asked for it is in the audit trail. */
  EvidenceRecords.TextPage textForAgent(UUID evidenceId, UUID assessmentId, int page) {
    Source source = ofAssessment(evidenceId, assessmentId);
    List<String> pages = pages(source, AGENT_READ, false);
    if (page < 1 || page > pages.size()) {
      throw ApiException.notFound();
    }
    return new EvidenceRecords.TextPage(
        source.versionNo(), page, pages.size(), pages.get(page - 1));
  }

  List<Integer> locate(UUID evidenceId, UUID assessmentId, List<String> quotes) {
    List<String> pages = pages(ofAssessment(evidenceId, assessmentId), AGENT_READ, true);
    return quotes.stream().map(q -> CleanedText.locate(pages, q)).toList();
  }

  /** {@link EvidenceRecords#currentVersion}. */
  UUID currentVersion(UUID evidenceId, UUID assessmentId) {
    return ofAssessment(evidenceId, assessmentId).evidenceVersionId();
  }

  /** {@link EvidenceRecords#checkAnswers}. */
  UUID checkAnswers(
      UUID evidenceId,
      int evidenceVersion,
      UUID assessmentId,
      String requirementId,
      String definitionId,
      Map<String, JsonNode> values) {
    Source source = ofAssessment(evidenceId, assessmentId);
    VersionContext version = versions.current(assessmentId).orElseThrow(ApiException::notFound);
    if (evidenceVersion != source.versionNo()) {
      throw ApiException.conflict(
          "EVIDENCE_SUPERSEDED", "There is a newer version of this evidence");
    }
    EvidenceDefinition definition = definition(version, definitionId);
    if (!definition.requirementIds().contains(requirementId)
        || !store.mapped(source.evidenceVersionId(), version.versionId()).contains(requirementId)) {
      throw ApiException.notFound();
    }
    requireAccepted(definition, source);
    checked(definition, values);
    return source.evidenceVersionId();
  }

  /** Suggestions from the files the product collected for a requirement; nothing is stored. */
  CollectedViews collectedAnswers(UUID assessmentId, String requirementId) {
    VersionContext version = EvidenceService.visible(versions.current(assessmentId).orElse(null));
    if (!transitions.tracks(version.versionId(), requirementId)) {
      throw ApiException.notFound();
    }
    List<EvidenceDefinition> definitions =
        catalogue.evidenceDefinitions(version.packVersionId()).stream()
            .filter(d -> d.requirementIds().contains(requirementId))
            .toList();
    List<CollectedView> found = new ArrayList<>();
    store.evidence(version.versionId(), requirementId).stream()
        .filter(i -> i.provider() != null)
        .limit(MAX_COLLECTED)
        .forEach(i -> {
          Source source = store.source(i.evidenceId()).orElseThrow(ApiException::notFound);
          Optional<CollectedAnswers.Collected> file = collected(source, "listCollectedAnswers");
          if (file.isEmpty()) {
            return;
          }
          audit.record(
              "listCollectedAnswers",
              AuditOutcome.SUCCESS,
              "evidence",
              source.evidenceId().toString(),
              Map.of("evidenceVersion", String.valueOf(source.versionNo())));
          for (EvidenceDefinition d : definitions) {
            boolean mapped =
                d.mappings().stream()
                    .anyMatch(m ->
                        m.provider().equals(source.provider())
                            && m.capability().equals(source.capability())
                            && !m.answers().isEmpty());
            if (mapped) {
              found.add(
                  new CollectedView(
                      source.evidenceId(),
                      source.versionNo(),
                      d.definitionId(),
                      source.provider(),
                      source.createdAt().toInstant().toString(),
                      file.get().notRead(),
                      file.get().limits(),
                      CollectedAnswers.of(file.get(), d, source.provider(), source.capability()),
                      List.of()));
            }
          }
        });
    return new CollectedViews(
        found.stream()
            .map(v ->
                new CollectedView(
                    v.evidenceId(),
                    v.evidenceVersion(),
                    v.definitionId(),
                    v.provider(),
                    v.readAt(),
                    v.notRead(),
                    v.limits(),
                    v.answers(),
                    v.answers().keySet().stream()
                        .filter(fact ->
                            found.stream()
                                .filter(o -> o.definitionId().equals(v.definitionId()))
                                .map(o -> o.answers().get(fact))
                                .anyMatch(a -> a != null && !a.equals(v.answers().get(fact))))
                        .toList()))
            .toList());
  }

  /**
   * What the product reads in newly collected evidence, for comparison only; empty when the file
   * cannot be opened now. No person is involved.
   */
  Map<String, JsonNode> collectedNow(UUID evidenceId, VersionContext version, String definitionId) {
    Source source = store.source(evidenceId).orElseThrow(ApiException::notFound);
    try {
      return collected(source, "watchCollectedEvidence")
          .map(f ->
              CollectedAnswers.of(
                  f, definition(version, definitionId), source.provider(), source.capability()))
          .orElse(Map.of());
    } catch (ApiException e) {
      return Map.of(); // the next daily look tries again
    }
  }

  /** The findings of the scanner reports in the current version of the evidence. */
  ScanViews scans(UUID evidenceId) {
    Source source = store.source(evidenceId).orElseThrow(ApiException::notFound);
    readable(source);
    List<EvidenceStore.StoredScan> scans = records.scans(source.evidenceVersionId());
    if (!scans.isEmpty()) {
      audit.record(
          "getScanResults",
          AuditOutcome.SUCCESS,
          "evidence",
          evidenceId.toString(),
          Map.of("evidenceVersion", String.valueOf(source.versionNo())));
    }
    return new ScanViews(
        source.versionNo(),
        scans.stream()
            .map(s ->
                new ScanView(
                    s.format(),
                    s.tool(),
                    s.toolVersion(),
                    s.target(),
                    s.scannedAt() == null ? null : s.scannedAt().toInstant().toString(),
                    s.completed(),
                    s.components(),
                    s.findings(),
                    s.notUnderstood(),
                    records.scanFindings(s.id())))
            .toList());
  }

  private Optional<CollectedAnswers.Collected> collected(Source source, String action) {
    if (source.provider() == null) {
      return Optional.empty();
    }
    if (!reading.tryAcquire()) {
      throw busy();
    }
    try {
      byte[] file = checkedFile(source, action);
      return EvidenceDefinition.SECURITY_TEST.equals(source.provider())
          ? tested(source)
          : CollectedAnswers.read(json, file);
    } finally {
      reading.release();
    }
  }

  /** How many weaknesses a security test listed; nothing if one of them was not understood. */
  private Optional<CollectedAnswers.Collected> tested(Source source) {
    List<EvidenceStore.StoredScan> scans = records.scans(source.evidenceVersionId());
    if (scans.size() != 1) {
      return Optional.empty();
    }
    EvidenceStore.StoredScan scan = scans.getFirst();
    List<EvidenceIntake.ScanFinding> listed = records.scanFindings(scan.id());
    if (scan.notUnderstood() > 0 || listed.size() != scan.findings()) {
      return Optional.empty();
    }
    ObjectNode atLeast = json.createObjectNode();
    int count = 0;
    for (String severity : List.of("critical", "high", "medium", "low", "info", "unknown")) {
      count += (int) listed.stream().filter(f -> f.severity().equals(severity)).count();
      atLeast.put(severity, count);
    }
    ObjectNode data = json.createObjectNode();
    data.set("atLeast", atLeast);
    return Optional.of(new CollectedAnswers.Collected(data, List.of(), null));
  }

  private static ApiException busy() {
    return new ApiException(
        HttpStatus.SERVICE_UNAVAILABLE, "TRY_AGAIN", "Too many files are being opened. Try again");
  }

  /** The pack says from where evidence for its questions may come. */
  private static void requireAccepted(EvidenceDefinition definition, Source source) {
    if (!definition.accepts(source.provider())) {
      throw ApiException.conflict(
          "SOURCE_NOT_ACCEPTED", "The compliance pack does not accept evidence from this source");
    }
  }

  private Source ofAssessment(UUID evidenceId, UUID assessmentId) {
    Source source = store.source(evidenceId).orElseThrow(ApiException::notFound);
    if (!source.assessmentId().equals(assessmentId)) {
      throw ApiException.notFound();
    }
    EvidenceService.visible(versions.current(assessmentId).orElse(null));
    return source;
  }

  private EvidenceDefinition definition(VersionContext version, String definitionId) {
    return catalogue.evidenceDefinitions(version.packVersionId()).stream()
        .filter(d -> d.definitionId().equals(definitionId))
        .findFirst()
        .orElseThrow(() -> invalid("The compliance pack does not ask for this evidence"));
  }

  private List<String> pages(Source source, String action, boolean names) {
    // The whole file is read for each page; few at a time, so that nobody uses up the memory.
    if (!reading.tryAcquire()) {
      throw busy();
    }
    try {
      return CleanedText.pages(json, checkedFile(source, action), names);
    } catch (IllegalArgumentException e) {
      throw refused(
          source, action, "EVIDENCE_UNAVAILABLE", "The text of this evidence cannot be shown");
    } finally {
      reading.release();
    }
  }

  /** The stored file, if it is the one whose checksum was recorded. */
  private byte[] checkedFile(Source source, String action) {
    byte[] bytes;
    try {
      bytes = content.read(source.objectKey());
    } catch (EvidenceContent.Unavailable e) {
      throw refused(
          source, action, "EVIDENCE_UNAVAILABLE", "The text of this evidence cannot be shown");
    }
    if (!sha256(bytes).equals(source.sha256())) {
      throw refused(
          source, action, "EVIDENCE_CHANGED", "The stored file is not the one that was checked");
    }
    return bytes;
  }

  private ApiException refused(Source source, String action, String code, String message) {
    audit.recordIndependently(
        action,
        AuditOutcome.DENIED,
        "evidence",
        source.evidenceId().toString(),
        Map.of("evidenceVersion", String.valueOf(source.versionNo()), "reason", code));
    return ApiException.conflict(code, message);
  }

  /** What the pack asks for a requirement, the evidence there is, and what was recorded of it. */
  RequirementEvidence ofRequirement(UUID assessmentId, String requirementId) {
    VersionContext version = EvidenceService.visible(versions.current(assessmentId).orElse(null));
    if (!transitions.tracks(version.versionId(), requirementId)) {
      throw ApiException.notFound();
    }
    UUID me = me();
    List<Reading> readings =
        store.readings(version.versionId(), requirementId).stream()
            .filter(Reading::counts)
            .toList();
    Set<UUID> people = new HashSet<>();
    readings.forEach(r -> people.add(r.recordedBy()));
    Map<UUID, String> emails = members.emails(people);
    Optional<ClosureEvidence.Repair> repair = closures.repair(version.versionId(), requirementId);
    List<EvidenceDefinition> asked =
        catalogue.evidenceDefinitions(version.packVersionId()).stream()
            .filter(d -> d.requirementIds().contains(requirementId))
            .toList();
    List<ItemView> items = new ArrayList<>();
    for (Item item : store.evidence(version.versionId(), requirementId)) {
      items.add(
          new ItemView(
              item.evidenceId(),
              item.versionNo(),
              item.fileName(),
              item.provider() == null ? EvidenceDefinition.UPLOAD : item.provider(),
              item.trustLevel(),
              me.equals(item.collectedBy()) || item.connectedBy().contains(me),
              item.createdAt().toInstant().toString(),
              repair.isEmpty() || repair.get().counts(item.evidenceId(), item.createdAt()),
              !item.assessmentId().equals(assessmentId),
              asked.stream()
                  .map(EvidenceDefinition::definitionId)
                  .filter(d ->
                      item.assessmentId().equals(assessmentId)
                          || store
                              .answerable(item.evidenceVersionId(), version.versionId(), d)
                              .contains(requirementId))
                  .toList(),
              readings.stream()
                  .filter(r -> r.evidenceVersionId().equals(item.evidenceVersionId()))
                  .map(r ->
                      new ReadingView(
                          r.definitionId(),
                          json.readTree(r.answersJson()),
                          r.procedureTypes(),
                          r.evidenceDate(),
                          emails.get(r.recordedBy()),
                          me.equals(r.recordedBy()),
                          r.createdAt().toInstant().toString(),
                          r.collectedAnswersJson() == null
                              ? null
                              : json.readTree(r.collectedAnswersJson())))
                  .toList()));
    }
    List<DefinitionView> definitions =
        asked.stream()
            .map(d ->
                new DefinitionView(
                    d.definitionId(),
                    d.title(),
                    d.validityDays(),
                    d.questions().stream()
                        .map(q -> new QuestionView(q.fact(), q.type(), q.text()))
                        .toList(),
                    d.acceptableSources()))
            .toList();
    return new RequirementEvidence(definitions, items);
  }

  /**
   * Stores the answers; a requirement whose evidence was found sufficient is judged again.
   *
   * @param assessmentId the assessment they are for, or null for the evidence's own. Another one
   *     only where the evidence was accepted: then it is mapped there.
   */
  Map<String, Object> record(UUID evidenceId, UUID assessmentId, Answers answers) {
    UUID me = me();
    Source source = store.source(evidenceId).orElseThrow(ApiException::notFound);
    VersionContext version =
        EvidenceService.visible(
            versions
                .current(assessmentId == null ? source.assessmentId() : assessmentId)
                .orElse(null));
    if (!version.assessmentId().equals(source.assessmentId())
        && store.mapped(source.evidenceVersionId(), version.versionId()).isEmpty()) {
      throw ApiException.notFound();
    }
    if (versions.lockShared(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    if (source.contributedBy(me)) {
      audit.recordIndependently(
          "recordEvidenceFacts",
          AuditOutcome.DENIED,
          "evidence",
          evidenceId.toString(),
          Map.of("reason", "EVIDENCE_READING_OWN"));
      throw ReadingStore.own();
    }
    if (answers.evidenceVersion() != source.versionNo()) {
      throw ApiException.conflict(
          "EVIDENCE_SUPERSEDED", "There is a newer version of this evidence");
    }
    EvidenceDefinition definition = definition(version, answers.definitionId());
    requireAccepted(definition, source);
    // The result of a test shows what was tested, and nothing else shows that.
    boolean tested = EvidenceDefinition.SECURITY_TEST.equals(source.provider());
    if (tested
        ? !answers.procedureTypes().equals(List.of("test"))
        : answers.procedureTypes().contains("test")) {
      throw invalid("Only the result of a security test, and nothing else, counts as a test");
    }
    // Nobody records what a file shows that cannot be opened. What the product read itself is kept
    // next to the answers, so that whoever confirms them sees a difference.
    Map<String, JsonNode> read = Map.of();
    if (source.provider() == null) {
      checkedFile(source, "recordEvidenceFacts");
    } else {
      read =
          collected(source, "recordEvidenceFacts")
              .map(f -> CollectedAnswers.of(f, definition, source.provider(), source.capability()))
              .orElse(Map.of());
    }
    String collectedAnswers = read.isEmpty() ? null : json.writeValueAsString(read);
    // Sorted, like every writer of several requirement rows.
    List<String> requirements =
        new ArrayList<>(
            store.answerable(
                source.evidenceVersionId(), version.versionId(), definition.definitionId()));
    requirements.retainAll(definition.requirementIds());
    if (requirements.isEmpty()) {
      throw invalid("The evidence does not belong to a requirement of this definition");
    }
    String values = json.writeValueAsString(checked(definition, answers.values()));
    if (answers.evidenceDate().isAfter(LocalDate.now(clock.withZone(ZoneOffset.UTC)).plusDays(1))) {
      throw invalid("The evidence cannot be from the future");
    }
    // Otherwise a file collected long ago could be passed off as fresh.
    if (source.provider() != null
        && answers
            .evidenceDate()
            .isAfter(source.createdAt().atZoneSameInstant(ZoneOffset.UTC).toLocalDate())) {
      throw invalid("Collected evidence is not younger than the day it was read");
    }
    for (String requirementId : requirements) {
      transitions.lock(version, requirementId);
    }
    UUID id = UUID.randomUUID();
    store.insert(
        new NewReading(
            id,
            source.evidenceVersionId(),
            version.versionId(),
            definition.definitionId(),
            definition.factKey(),
            requirements,
            values,
            answers.procedureTypes().stream().distinct().sorted().toList(),
            answers.evidenceDate(),
            me,
            collectedAnswers));
    if (answers.suggestionId() != null) {
      suggestions.takeOverAnswers(
          answers.suggestionId(),
          version.versionId(),
          source.evidenceVersionId(),
          definition.definitionId(),
          id);
    }
    List<String> reopened = new ArrayList<>();
    for (String requirementId : requirements) {
      if (transitions.recordEvidenceAnswered(version, requirementId, me)) {
        reopened.add(requirementId);
      }
    }
    audit.record(
        "recordEvidenceFacts",
        AuditOutcome.SUCCESS,
        "evidence",
        evidenceId.toString(),
        Map.ofEntries(
            Map.entry("assessmentId", version.assessmentId().toString()),
            Map.entry("readingId", id.toString()),
            Map.entry("definitionId", definition.definitionId()),
            Map.entry("requirements", String.join(",", requirements)),
            Map.entry("answers", values),
            Map.entry("collectedAnswers", String.valueOf(collectedAnswers)),
            Map.entry("evidenceDate", answers.evidenceDate().toString()),
            Map.entry("suggestionId", String.valueOf(answers.suggestionId()))));
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("readingId", id.toString());
    body.put("reopened", reopened);
    return body;
  }

  /** Only questions of the definition, each with a value of its type. */
  private static Map<String, JsonNode> checked(
      EvidenceDefinition definition, Map<String, JsonNode> values) {
    if (values.isEmpty()) {
      throw invalid("Answer at least one question");
    }
    Map<String, Question> questions = new LinkedHashMap<>();
    definition.questions().forEach(q -> questions.put(q.fact(), q));
    Map<String, JsonNode> result = new TreeMap<>();
    values.forEach((fact, value) -> {
      Question question = questions.get(fact);
      if (question == null || !fits(question, value)) {
        throw invalid("An answer does not fit the questions of the compliance pack");
      }
      result.put(fact, value);
    });
    return result;
  }

  static boolean fits(Question question, JsonNode value) {
    return value != null
        && switch (question.type()) {
          case "boolean" -> value.isBoolean();
          case "integer" ->
              value.isIntegralNumber()
                  && value.canConvertToLong()
                  && Math.abs(value.asLong()) <= MAX_NUMBER;
          default -> false;
        };
  }

  private static ApiException invalid(String message) {
    return ApiException.badRequest("INVALID_READING", message);
  }

  private static UUID me() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
