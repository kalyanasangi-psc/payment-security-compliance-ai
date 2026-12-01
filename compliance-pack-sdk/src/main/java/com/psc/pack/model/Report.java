package com.psc.pack.model;

import java.util.ArrayList;
import java.util.List;

/** Outcome of an SDK command: a list of issues; the report passes when there are none. */
public final class Report {

  private final List<Issue> issues = new ArrayList<>();

  public void add(Issue issue) {
    issues.add(issue);
  }

  public void addAll(List<Issue> more) {
    issues.addAll(more);
  }

  public List<Issue> issues() {
    return List.copyOf(issues);
  }

  public boolean passed() {
    return issues.isEmpty();
  }
}
