package com.psc.core.architecture.internal;

import com.psc.core.architecture.internal.Model.DataFlow;
import com.psc.core.architecture.internal.Model.Element;
import com.psc.core.architecture.internal.Model.Part;
import com.psc.core.architecture.internal.Model.Relationship;
import com.psc.core.architecture.internal.Model.TrustBoundary;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** What is different between two versions (FR-ARCH-06). Parts are the same if their id is. */
record ModelDiff(List<Change> changes, List<String> affectedComponents) {

  /** One part that came, went or changed; {@code before} or {@code after} is null accordingly. */
  record Change(
      String part,
      String id,
      String change,
      Map<String, Object> before,
      Map<String, Object> after) {}

  static ModelDiff of(Model before, Model after) {
    List<Change> changes = new ArrayList<>();
    Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    Map<String, String> was = names(before);
    Map<String, String> is = names(after);
    compare("element", was, before.elements(), is, after.elements(), changes, names);
    compare("relationship", was, before.relationships(), is, after.relationships(), changes, names);
    compare("data_flow", was, before.dataFlows(), is, after.dataFlows(), changes, names);
    compare(
        "trust_boundary",
        was,
        before.trustBoundaries(),
        is,
        after.trustBoundaries(),
        changes,
        names);
    return new ModelDiff(List.copyOf(changes), List.copyOf(names));
  }

  private static <T extends Part> void compare(
      String part,
      Map<String, String> before,
      List<T> old,
      Map<String, String> after,
      List<T> now,
      List<Change> changes,
      Set<String> names) {
    Map<String, T> oldById = byId(old);
    Map<String, T> nowById = byId(now);
    Stream.concat(old.stream(), now.stream())
        .map(Part::id)
        .distinct()
        .forEach(id -> {
          T was = oldById.get(id);
          T is = nowById.get(id);
          if (was != null && is != null && was.content().equals(is.content())) {
            return;
          }
          if (was != null) {
            touched(before, was, names);
          }
          if (is != null) {
            touched(after, is, names);
          }
          changes.add(
              new Change(
                  part,
                  id,
                  was == null ? "added" : is == null ? "removed" : "changed",
                  was == null ? null : was.content(),
                  is == null ? null : is.content()));
        });
  }

  /** The components a change is about, by the names they have in that version. */
  private static void touched(Map<String, String> model, Part part, Set<String> names) {
    List<String> ids =
        switch (part) {
          case Element e -> List.of(e.elementId());
          case Relationship r -> List.of(r.from(), r.to());
          case DataFlow f -> f.path();
          case TrustBoundary b -> b.members();
        };
    ids.stream().map(model::get).filter(java.util.Objects::nonNull).forEach(names::add);
  }

  /** The name of each component by its id. */
  private static Map<String, String> names(Model model) {
    return model.elements().stream()
        .collect(Collectors.toMap(Element::elementId, Element::name, (a, b) -> a));
  }

  private static <T extends Part> Map<String, T> byId(List<T> parts) {
    return parts.stream()
        .collect(Collectors.toMap(Part::id, p -> p, (a, b) -> a, LinkedHashMap::new));
  }
}
