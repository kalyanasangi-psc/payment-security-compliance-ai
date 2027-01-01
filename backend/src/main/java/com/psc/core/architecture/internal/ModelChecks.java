package com.psc.core.architecture.internal;

import com.psc.core.architecture.internal.Model.DataFlow;
import com.psc.core.architecture.internal.Model.Element;
import com.psc.core.architecture.internal.Model.Relationship;
import com.psc.core.architecture.internal.Model.TrustBoundary;
import com.psc.core.shared.web.ApiException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Whether the parts of a model fit together. What the texts say is checked elsewhere. */
final class ModelChecks {

  static final int MAX_ELEMENTS = 500;
  static final int MAX_RELATIONSHIPS = 2000;
  static final int MAX_FLOWS = 300;
  static final int MAX_BOUNDARIES = 100;
  static final int MAX_PATH = 50;

  private static final Pattern ID = Pattern.compile("^[a-z]{1,4}-[0-9]{1,5}$");

  /**
   * The form of a component name in facts and scope decisions; an ARN would be an account number.
   */
  private static final Pattern NAME =
      Pattern.compile("^(?![Aa][Rr][Nn]:)[A-Za-z0-9](?:[A-Za-z0-9 ._:-]{0,126}[A-Za-z0-9._:-])?$");

  private static final Pattern VERSION = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._+ -]{0,63}$");

  private static final Pattern ADDRESS = Pattern.compile("^(\\d{1,3}(?:\\.\\d{1,3}){3}):\\d{1,5}$");

  private ModelChecks() {}

  static void require(Model model) {
    atMost(model.elements(), MAX_ELEMENTS, "components");
    atMost(model.relationships(), MAX_RELATIONSHIPS, "connections");
    atMost(model.dataFlows(), MAX_FLOWS, "data flows");
    atMost(model.trustBoundaries(), MAX_BOUNDARIES, "trust boundaries");
    if (model.elements().isEmpty()) {
      throw invalid("Name at least one component");
    }
    Set<String> ids = new HashSet<>();
    Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    for (Element e : model.elements()) {
      id(e.elementId(), ids);
      known(e.type(), Model.ELEMENT_TYPES, "kind of component");
      name(e.name(), names);
      if (e.componentVersion() != null && !VERSION.matcher(e.componentVersion()).matches()) {
        throw invalid("Write a component's version with letters, digits and . _ + - only");
      }
    }
    Set<String> elements = Set.copyOf(ids);
    Set<List<String>> relations = new HashSet<>();
    for (Relationship r : model.relationships()) {
      id(r.relationshipId(), ids);
      known(r.type(), Model.RELATIONSHIP_TYPES, "kind of connection");
      exist(List.of(text(r.from()), text(r.to())), elements);
      if (r.from().equals(r.to())) {
        throw invalid("A connection joins two different components");
      }
      if (!relations.add(List.of(r.from(), r.to(), r.type()))) {
        throw invalid("The same connection is there twice");
      }
    }
    for (DataFlow f : model.dataFlows()) {
      id(f.flowId(), ids);
      known(f.kind(), Model.FLOW_KINDS, "kind of data flow");
      f.dataTypes().forEach(t -> known(t, Model.DATA_TYPES, "kind of data"));
      if (f.dataTypes().isEmpty() || new HashSet<>(f.dataTypes()).size() != f.dataTypes().size()) {
        throw invalid("Name each kind of data of a flow once");
      }
      if (f.path().size() < 2 || f.path().size() > MAX_PATH) {
        throw invalid("A data flow leads through 2 to " + MAX_PATH + " components");
      }
      exist(f.path(), elements);
      for (int i = 1; i < f.path().size(); i++) {
        if (f.path().get(i).equals(f.path().get(i - 1))) {
          throw invalid("A data flow leads from one component to another");
        }
      }
    }
    Set<String> boundaries = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    for (TrustBoundary b : model.trustBoundaries()) {
      id(b.boundaryId(), ids);
      name(b.name(), boundaries);
      exist(b.members(), elements);
      if (new HashSet<>(b.members()).size() != b.members().size()) {
        throw invalid("A component is in a trust boundary once");
      }
    }
  }

  /**
   * The texts a person chose, in every order in which they can be read one after the other: a
   * number could be spread over several of them. Ids are not among them: they have a fixed form
   * without room for a number, and lists of them are not shown as text.
   */
  static List<List<String>> texts(Model model) {
    List<String> names = model.elements().stream().map(Element::name).toList();
    List<String> versions =
        model.elements().stream()
            .map(Element::componentVersion)
            .filter(java.util.Objects::nonNull)
            .toList();
    List<String> boundaries = model.trustBoundaries().stream().map(TrustBoundary::name).toList();
    List<String> mixed = new ArrayList<>();
    for (Element e : model.elements()) {
      mixed.add(e.name());
      if (e.componentVersion() != null) {
        mixed.add(e.componentVersion());
      }
    }
    mixed.addAll(boundaries);
    List<List<String>> lists = new ArrayList<>();
    for (List<String> list : List.of(mixed, names, versions, boundaries)) {
      lists.add(list);
      lists.add(list.stream().sorted(String.CASE_INSENSITIVE_ORDER).toList());
      lists.add(list.stream().map(ModelChecks::spaced).toList());
    }
    return lists;
  }

  /** A colon can part a number too; the port of a network address is no piece of one. */
  private static String spaced(String text) {
    return ADDRESS.matcher(text).replaceFirst("$1").replace(':', ' ');
  }

  private static void atMost(List<?> parts, int most, String what) {
    if (parts.size() > most) {
      throw invalid("At most " + most + " " + what + " fit into one version");
    }
  }

  private static void id(String id, Set<String> seen) {
    if (!ID.matcher(text(id)).matches() || !seen.add(id)) {
      throw invalid("Each part needs an id of its own, such as c-1");
    }
  }

  private static void name(String name, Set<String> seen) {
    if (!NAME.matcher(text(name)).matches()) {
      throw invalid("Write names with letters, digits, spaces and . _ : - only");
    }
    if (!seen.add(name)) {
      throw invalid("The same name is there twice");
    }
  }

  private static void known(String value, Set<String> allowed, String what) {
    if (!allowed.contains(text(value))) {
      throw invalid("Unknown " + what);
    }
  }

  private static void exist(List<String> ids, Set<String> elements) {
    for (String id : ids) {
      if (!elements.contains(text(id))) {
        throw invalid("A part names a component that is not there");
      }
    }
  }

  /** Whether a name, and a version if there is one, have the form that is asked for here. */
  static boolean fits(String name, String version) {
    return NAME.matcher(name).matches() && (version == null || VERSION.matcher(version).matches());
  }

  /** Whether a path names known components and goes from one to another. */
  static boolean leads(List<String> path) {
    for (int i = 0; i < path.size(); i++) {
      if (path.get(i) == null || (i > 0 && path.get(i).equals(path.get(i - 1)))) {
        return false;
      }
    }
    return path.size() >= 2 && path.size() <= MAX_PATH;
  }

  private static String text(String value) {
    return value == null ? "" : value;
  }

  private static ApiException invalid(String message) {
    return ApiException.badRequest("INVALID_REQUEST", message);
  }
}
