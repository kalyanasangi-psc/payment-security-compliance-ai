package com.psc.core.reporting.internal;

import java.util.List;

/**
 * What a report says, in one shape for every format and for the portal, so that all of them show
 * the same. Stored as JSON and never changed; the label is kept beside it because an approval
 * changes it.
 *
 * @param about the metadata of FR-REP-04, in every report whatever the template says
 * @param limitations what the report does not show, in every report
 */
record ReportContent(
    String schemaVersion,
    String reportType,
    String title,
    String templateId,
    String createdAt,
    List<Field> about,
    List<Section> sections,
    List<String> limitations) {

  ReportContent {
    about = List.copyOf(about);
    sections = List.copyOf(sections);
    limitations = List.copyOf(limitations);
  }

  /** One named value; {@code name} stays the same whatever the label says. */
  record Field(String name, String label, String value) {}

  /** A part of the report; {@code table} is null when it has none. */
  record Section(
      String sectionId,
      String title,
      List<String> notes,
      List<Field> fields,
      Table table,
      List<Item> items) {

    Section {
      notes = List.copyOf(notes);
      fields = List.copyOf(fields);
      items = List.copyOf(items);
    }
  }

  record Column(String name, String label) {}

  record Table(List<Column> columns, List<List<String>> rows) {

    Table {
      columns = List.copyOf(columns);
      rows = rows.stream().map(List::copyOf).toList();
    }
  }

  /** One finding or measure with all its fields. */
  record Item(String title, List<Field> fields) {

    Item {
      fields = List.copyOf(fields);
    }
  }
}
