package com.psc.core.reporting.internal;

import com.psc.core.reporting.internal.ReportContent.Field;
import com.psc.core.reporting.internal.ReportContent.Item;
import com.psc.core.reporting.internal.ReportContent.Section;
import com.psc.core.reporting.internal.ReportService.Printable;
import com.psc.core.shared.text.VisibleText;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * An Excel file with text cells only: no formulas, links, macros or outside references. Text that a
 * spreadsheet could take for a formula gets an apostrophe in front (FR-REP-07), which matters once
 * the sheet is saved as CSV.
 */
final class XlsxWriter {

  private static final int MAX_CELL = 32_767;
  private static final String MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
  private static final String REL =
      "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
  private static final String PACKAGE = "http://schemas.openxmlformats.org/package/2006/";
  private static final String TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.";

  private record Row(boolean bold, List<String> cells) {}

  private record Sheet(String name, List<Row> rows) {}

  private XlsxWriter() {}

  static byte[] write(Printable p) {
    List<Sheet> sheets = sheets(p);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      StringBuilder types =
          new StringBuilder("<Types xmlns=\"" + PACKAGE + "content-types\">")
              .append("<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-")
              .append("package.relationships+xml\"/><Default Extension=\"xml\"")
              .append(" ContentType=\"application/xml\"/><Override PartName=\"/xl/workbook.xml\"")
              .append(" ContentType=\"" + TYPE + "sheet.main+xml\"/>")
              .append("<Override PartName=\"/xl/styles.xml\" ContentType=\"")
              .append(TYPE + "styles+xml\"/>");
      StringBuilder names =
          new StringBuilder("<workbook xmlns=\"" + MAIN + "\" xmlns:r=\"" + REL + "\"><sheets>");
      StringBuilder links = new StringBuilder("<Relationships xmlns=\"" + PACKAGE);
      links.append("relationships\"><Relationship Id=\"styles\" Type=\"" + REL);
      links.append("/styles\" Target=\"styles.xml\"/>");
      for (int i = 1; i <= sheets.size(); i++) {
        types
            .append("<Override PartName=\"/xl/worksheets/sheet" + i + ".xml\" ContentType=\"")
            .append(TYPE + "worksheet+xml\"/>");
        names
            .append("<sheet name=\"" + escape(sheets.get(i - 1).name()) + "\" sheetId=\"" + i)
            .append("\" r:id=\"s" + i + "\"/>");
        links
            .append("<Relationship Id=\"s" + i + "\" Type=\"" + REL + "/worksheet\"")
            .append(" Target=\"worksheets/sheet" + i + ".xml\"/>");
      }
      put(zip, "[Content_Types].xml", types.append("</Types>"));
      put(
          zip,
          "_rels/.rels",
          "<Relationships xmlns=\""
              + PACKAGE
              + "relationships\"><Relationship Id=\"workbook\""
              + " Type=\""
              + REL
              + "/officeDocument\" Target=\"xl/workbook.xml\"/>"
              + "</Relationships>");
      put(zip, "xl/workbook.xml", names.append("</sheets></workbook>"));
      put(zip, "xl/_rels/workbook.xml.rels", links.append("</Relationships>"));
      put(zip, "xl/styles.xml", styles());
      for (int i = 1; i <= sheets.size(); i++) {
        put(zip, "xl/worksheets/sheet" + i + ".xml", sheet(sheets.get(i - 1)));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  private static List<Sheet> sheets(Printable p) {
    ReportContent c = p.content();
    Set<String> used = new HashSet<>();
    List<Sheet> sheets = new ArrayList<>();
    List<Row> about = new ArrayList<>(heading(p, c.title()));
    c.about().forEach(f -> about.add(row(f)));
    about.add(new Row(false, List.of("Checksum of the content", p.sha256())));
    about.add(new Row(false, List.of()));
    about.add(new Row(true, List.of("Limitations")));
    c.limitations().forEach(l -> about.add(new Row(false, List.of(l))));
    sheets.add(new Sheet(name("About this report", used), about));
    for (Section s : c.sections()) {
      List<Row> rows = new ArrayList<>(heading(p, s.title()));
      s.notes().forEach(n -> rows.add(new Row(false, List.of(n))));
      s.fields().forEach(f -> rows.add(row(f)));
      if (s.table() != null) {
        rows.add(
            new Row(true, s.table().columns().stream().map(ReportContent.Column::label).toList()));
        s.table().rows().forEach(r -> rows.add(new Row(false, r)));
      }
      if (!s.items().isEmpty()) {
        rows.add(new Row(true, s.items().getFirst().fields().stream().map(Field::label).toList()));
        for (Item item : s.items()) {
          rows.add(new Row(false, item.fields().stream().map(Field::value).toList()));
        }
      }
      sheets.add(new Sheet(name(s.title(), used), rows));
    }
    return sheets;
  }

  /** Every sheet says what it is, also when it is copied out of the file. */
  private static List<Row> heading(Printable p, String title) {
    String approved =
        p.approvedBy() == null
            ? "Not reviewed by a second person"
            : "Reviewed by " + p.approvedBy() + " on " + p.approvedAt().toLocalDate();
    return List.of(
        new Row(true, List.of(p.label().text())),
        new Row(false, List.of(ReportLabel.STATEMENT)),
        new Row(false, List.of(approved)),
        new Row(false, List.of()),
        new Row(true, List.of(title)));
  }

  private static Row row(Field f) {
    return new Row(false, List.of(f.label(), f.value()));
  }

  /** Excel allows 31 characters, some not, and no name twice. */
  private static String name(String title, Set<String> used) {
    String base = VisibleText.of(title).replaceAll("[\\[\\]:*?/\\\\'\\n]", " ").strip();
    base = base.isEmpty() ? "Sheet" : base;
    String name = base.substring(0, Math.min(31, base.length()));
    for (int i = 2; !used.add(name.toLowerCase(Locale.ROOT)); i++) {
      name = base.substring(0, Math.min(27, base.length())) + " " + i;
    }
    return name;
  }

  private static StringBuilder sheet(Sheet sheet) {
    StringBuilder xml = new StringBuilder("<worksheet xmlns=\"" + MAIN + "\"><cols>");
    xml.append("<col min=\"1\" max=\"26\" width=\"32\" customWidth=\"1\"/></cols><sheetData>");
    int number = 0;
    for (Row row : sheet.rows()) {
      number++;
      xml.append("<row r=\"").append(number).append("\">");
      for (int i = 0; i < row.cells().size(); i++) {
        xml.append("<c r=\"").append((char) ('A' + i)).append(number).append("\" s=\"");
        // The sentence and the limitations run over the empty cells beside them.
        xml.append(row.bold() ? 1 : row.cells().size() == 1 ? 0 : 2);
        xml.append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">");
        xml.append(escape(neutral(row.cells().get(i)))).append("</t></is></c>");
      }
      xml.append("</row>");
    }
    return xml.append("</sheetData></worksheet>");
  }

  /** Text that stays text in every spreadsheet program. */
  static String neutral(String value) {
    String text = VisibleText.of(value);
    String start = text.stripLeading();
    if (!start.isEmpty() && "=+-@".indexOf(start.charAt(0)) >= 0) {
      text = "'" + text;
    }
    if (text.length() > MAX_CELL) {
      String mark = " [shortened: see the PDF or JSON file]";
      text = text.substring(0, MAX_CELL - mark.length()) + mark;
    }
    return text;
  }

  private static String escape(String text) {
    return text.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;");
  }

  private static String styles() {
    return "<styleSheet xmlns=\""
        + MAIN
        + "\"><fonts count=\"2\"><font><sz val=\"11\"/>"
        + "<name val=\"Calibri\"/></font><font><b/><sz val=\"11\"/><name val=\"Calibri\"/></font>"
        + "</fonts><fills count=\"2\"><fill><patternFill patternType=\"none\"/></fill><fill>"
        + "<patternFill patternType=\"gray125\"/></fill></fills><borders count=\"1\"><border>"
        + "<left/><right/><top/><bottom/><diagonal/></border></borders><cellStyleXfs count=\"1\">"
        + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
        + "<cellXfs count=\"3\"><xf numFmtId=\"49\" fontId=\"0\" fillId=\"0\" borderId=\"0\""
        + " xfId=\"0\" applyNumberFormat=\"1\"/><xf numFmtId=\"49\" fontId=\"1\" fillId=\"0\""
        + " borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\" applyFont=\"1\"/><xf numFmtId=\"49\""
        + " fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\""
        + " applyAlignment=\"1\"><alignment vertical=\"top\" wrapText=\"1\"/></xf></cellXfs>"
        + "</styleSheet>";
  }

  private static void put(ZipOutputStream zip, String name, CharSequence xml) throws IOException {
    ZipEntry entry = new ZipEntry(name);
    entry.setTime(0);
    zip.putNextEntry(entry);
    zip.write(
        ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" + xml)
            .getBytes(StandardCharsets.UTF_8));
    zip.closeEntry();
  }
}
