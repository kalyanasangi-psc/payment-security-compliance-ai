package com.psc.core.reporting.internal;

import com.psc.core.reporting.internal.ReportContent.Field;
import com.psc.core.reporting.internal.ReportContent.Item;
import com.psc.core.reporting.internal.ReportContent.Section;
import com.psc.core.reporting.internal.ReportContent.Table;
import com.psc.core.reporting.internal.ReportService.Printable;
import com.psc.core.shared.text.VisibleText;
import com.psc.core.shared.web.ApiException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDPageContentStream.AppendMode;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.state.RenderingMode;
import org.springframework.http.HttpStatus;

/**
 * A PDF drawn line by line from the content. Everything is text: there is no function here that
 * reads a link, a picture, HTML or a file, and the document has no links, scripts, forms or
 * attachments. Characters the font does not have get a visible mark.
 */
final class PdfWriter {

  /** More pages are refused; the other formats have no such limit. */
  static final int MAX_PAGES = 2000;

  /** Stands for a character that the font does not have. */
  static final String MISSING = "\u25a1";

  static final String MISSING_NOTE =
      "Some characters cannot be shown in this file and are marked with "
          + MISSING
          + ". The portal and the Excel and JSON files show them.";

  /** Part of the library; it has no bold one, so headings are drawn with a thicker line. */
  private static final String FONT = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";

  private static final float MARGIN = 48;
  private static final float TOP = PDRectangle.A4.getHeight() - 76;
  private static final float BOTTOM = 64;
  private static final float WIDTH = PDRectangle.A4.getWidth() - 2 * MARGIN;
  private static final float TEXT = 9.5f;
  private static final float SMALL = 8.5f;
  private static final float GAP = 8;

  /** A font that knows which characters it can show and how wide they are. */
  private final class Face {
    private final PDFont font;
    private final boolean heavy;
    private final Map<Integer, Float> widths = new HashMap<>();

    Face(PDFont font, boolean heavy) {
      this.font = font;
      this.heavy = heavy;
    }

    /** Width at size 1, or a negative number for a character the font does not have. */
    private float width(int character) {
      return widths.computeIfAbsent(
          character,
          c -> {
            byte direction = Character.getDirectionality(c);
            if (direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT
                || direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) {
              return -1f; // It would come out in the wrong order.
            }
            try {
              return font.getStringWidth(Character.toString(c)) / 1000;
            } catch (IllegalArgumentException | IOException e) {
              return -1f;
            }
          });
    }

    String shown(String text) {
      StringBuilder out = new StringBuilder(text.length());
      VisibleText.of(text)
          .codePoints()
          .forEach(c -> {
            if (c == '\n' || width(c) >= 0) {
              out.appendCodePoint(c);
            } else {
              missing = true;
              out.append(MISSING);
            }
          });
      return out.toString();
    }

    float width(String text) {
      return (float) text.codePoints().mapToDouble(this::width).sum();
    }

    /** Lines that fit; a word that is too long is broken. */
    List<String> wrap(String text, float size, float room) {
      List<String> lines = new ArrayList<>();
      for (String paragraph : shown(text).split("\n", -1)) {
        StringBuilder line = new StringBuilder();
        float used = 0;
        for (String word : paragraph.split(" ")) {
          float w = width(word) * size;
          float space = line.isEmpty() ? 0 : width(' ') * size;
          if (used + space + w <= room) {
            line.append(space > 0 ? " " : "").append(word);
            used += space + w;
            continue;
          }
          if (!line.isEmpty()) {
            lines.add(line.toString());
            line.setLength(0);
            used = 0;
          }
          for (int c : word.codePoints().toArray()) {
            float cw = width(c) * size;
            if (used + cw > room && !line.isEmpty()) {
              lines.add(line.toString());
              line.setLength(0);
              used = 0;
            }
            line.appendCodePoint(c);
            used += cw;
          }
        }
        lines.add(line.toString());
      }
      return lines;
    }
  }

  private final PDDocument document;
  private final Face regular;
  private final Face bold;
  private PDPageContentStream stream;
  private float y;
  private boolean missing;

  private PdfWriter(PDDocument document) throws IOException {
    this.document = document;
    PDFont font;
    try (InputStream in = PDDocument.class.getResourceAsStream(FONT)) {
      font = PDType0Font.load(document, in, true);
    }
    this.regular = new Face(font, false);
    this.bold = new Face(font, true);
  }

  static byte[] write(Printable p) {
    try (PDDocument document = new PDDocument()) {
      PdfWriter writer = new PdfWriter(document);
      writer.report(p);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      document.save(out);
      return out.toByteArray();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void report(Printable p) throws IOException {
    ReportContent c = p.content();
    page();
    text(bold, 18, c.title());
    y -= 6;
    fields(c.about());
    fields(
        List.of(
            new Field(
                "approval",
                "Review of this report",
                p.approvedBy() == null
                    ? "Not reviewed by a second person"
                    : "Reviewed by " + p.approvedBy() + " on " + p.approvedAt().toLocalDate()),
            new Field("sha256", "Checksum of the content", p.sha256())));
    heading("Limitations");
    for (String limitation : c.limitations()) {
      text(regular, TEXT, "- " + limitation);
    }
    for (Section s : c.sections()) {
      section(s);
    }
    if (missing) {
      y -= GAP;
      text(regular, TEXT, MISSING_NOTE);
    }
    stream.close();
    frame(p);
    var information = document.getDocumentInformation();
    information.setTitle(p.label().text() + ": " + c.title());
    information.setSubject(ReportLabel.STATEMENT);
  }

  private void section(Section s) throws IOException {
    heading(s.title());
    for (String note : s.notes()) {
      text(regular, TEXT, note);
    }
    fields(s.fields());
    if (s.table() != null) {
      y -= GAP;
      table(s.table());
    }
    for (Item item : s.items()) {
      y -= GAP;
      room(60);
      text(bold, 11, item.title());
      fields(item.fields());
    }
  }

  private void heading(String title) throws IOException {
    y -= 2 * GAP;
    room(60);
    text(bold, 13, title);
    y -= 2;
  }

  private void fields(List<Field> fields) throws IOException {
    for (Field f : fields) {
      columns(
          regular,
          TEXT,
          List.of(f.label(), f.value()),
          List.of(WIDTH * 0.28f, WIDTH * 0.72f),
          null);
    }
  }

  /** Columns get room by their longest text, up to a limit, so that long ones wrap. */
  private void table(Table table) throws IOException {
    int count = table.columns().size();
    float[] wanted = new float[count];
    List<String> head = table.columns().stream().map(ReportContent.Column::label).toList();
    for (int i = 0; i < count; i++) {
      wanted[i] = bold.width(bold.shown(head.get(i))) * SMALL + GAP;
      for (List<String> row : table.rows()) {
        float longest = regular.width(regular.shown(row.get(i)).replace("\n", " ")) * SMALL;
        wanted[i] = Math.max(wanted[i], Math.min(longest + GAP, WIDTH * 0.4f));
      }
    }
    float sum = 0;
    for (float w : wanted) {
      sum += w;
    }
    List<Float> widths = new ArrayList<>();
    for (float w : wanted) {
      widths.add(w * WIDTH / sum);
    }
    room(40);
    columns(bold, SMALL, head, widths, null);
    line(0.8f);
    for (List<String> row : table.rows()) {
      columns(regular, SMALL, row, widths, head);
      line(0.3f);
    }
  }

  /** One row of columns; it goes on on the next page, below {@code head} if there is one. */
  private void columns(
      Face face, float size, List<String> cells, List<Float> widths, List<String> head)
      throws IOException {
    List<List<String>> lines = new ArrayList<>();
    int height = 0;
    for (int i = 0; i < cells.size(); i++) {
      lines.add(face.wrap(cells.get(i), size, widths.get(i) - GAP));
      height = Math.max(height, lines.get(i).size());
    }
    for (int n = 0; n < height; n++) {
      if (y - size * 1.35f < BOTTOM) {
        page();
        if (head != null) {
          columns(bold, SMALL, head, widths, null);
          line(0.8f);
        }
      }
      y -= size * 1.35f;
      float x = MARGIN;
      for (int i = 0; i < cells.size(); i++) {
        if (n < lines.get(i).size()) {
          draw(stream, face, size, x, y, lines.get(i).get(n));
        }
        x += widths.get(i);
      }
    }
    y -= 2;
  }

  private void text(Face face, float size, String text) throws IOException {
    columns(face, size, List.of(text), List.of(WIDTH + GAP), null);
  }

  private void line(float width) throws IOException {
    y -= 1;
    stream.setLineWidth(width);
    stream.moveTo(MARGIN, y);
    stream.lineTo(MARGIN + WIDTH, y);
    stream.stroke();
    y -= 1;
  }

  private void room(float height) throws IOException {
    if (y - height < BOTTOM) {
      page();
    }
  }

  private void page() throws IOException {
    if (stream != null) {
      stream.close();
      stream = null;
    }
    if (document.getNumberOfPages() >= MAX_PAGES) {
      throw new ApiException(
          HttpStatus.UNPROCESSABLE_CONTENT,
          "REPORT_TOO_LONG",
          "The report has too many pages for a PDF; download it as Excel or JSON");
    }
    PDPage page = new PDPage(PDRectangle.A4);
    document.addPage(page);
    stream = new PDPageContentStream(document, page);
    y = TOP;
  }

  /** Label, statement and page number on every page (FR-REP-03). */
  private void frame(Printable p) throws IOException {
    int pages = document.getNumberOfPages();
    for (int i = 0; i < pages; i++) {
      try (PDPageContentStream s =
          new PDPageContentStream(document, document.getPage(i), AppendMode.APPEND, true, true)) {
        float top = PDRectangle.A4.getHeight() - 40;
        draw(s, bold, 10, MARGIN, top, p.label().text());
        draw(s, regular, SMALL, MARGIN, top - 13, p.content().title());
        draw(s, regular, 8, MARGIN, 40, ReportLabel.STATEMENT);
        draw(s, regular, 8, MARGIN, 28, "Page " + (i + 1) + " of " + pages);
      }
    }
  }

  private static void draw(
      PDPageContentStream s, Face face, float size, float x, float y, String text)
      throws IOException {
    if (text.isEmpty()) {
      return;
    }
    s.beginText();
    s.setFont(face.font, size);
    s.setRenderingMode(face.heavy ? RenderingMode.FILL_STROKE : RenderingMode.FILL);
    s.setLineWidth(size * 0.035f);
    s.newLineAtOffset(x, y);
    s.showText(text);
    s.endText();
  }
}
