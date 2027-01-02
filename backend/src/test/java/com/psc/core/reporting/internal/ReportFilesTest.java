package com.psc.core.reporting.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.reporting.internal.ReportContent.Column;
import com.psc.core.reporting.internal.ReportContent.Field;
import com.psc.core.reporting.internal.ReportContent.Item;
import com.psc.core.reporting.internal.ReportContent.Section;
import com.psc.core.reporting.internal.ReportContent.Table;
import com.psc.core.reporting.internal.ReportService.Printable;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The files themselves: label on every page, text that stays text, long and foreign text. */
class ReportFilesTest {

  private static Printable report(String text, int rows) {
    List<List<String>> table = new ArrayList<>();
    for (int i = 0; i < rows; i++) {
      table.add(List.of("R-" + i, text));
    }
    Section section =
        new Section(
            "one",
            "Results: [all] of them, and a title that is longer than a sheet name",
            List.of(text),
            List.of(new Field("a", "Name", text)),
            new Table(List.of(new Column("id", "Id"), new Column("text", "Text")), table),
            List.of(new Item("Item", List.of(new Field("b", "Value", text)))));
    ReportContent content =
        new ReportContent(
            "1.0",
            "scope_assessment",
            "Scope",
            "t",
            "2026-01-01T00:00:00Z",
            List.of(new Field("assessment", "Assessment", "Shop")),
            List.of(section, section),
            List.of("Only a sample."));
    return new Printable(
        UUID.randomUUID(),
        content,
        "{}",
        "0".repeat(64),
        ReportLabel.INTERNAL_READINESS,
        null,
        null,
        null);
  }

  private static List<String> pages(byte[] file) throws Exception {
    List<String> pages = new ArrayList<>();
    try (var document = Loader.loadPDF(file)) {
      for (int i = 1; i <= document.getNumberOfPages(); i++) {
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setStartPage(i);
        stripper.setEndPage(i);
        pages.add(stripper.getText(document));
      }
    }
    return pages;
  }

  /** Every part of the file, each checked to be well-formed XML. */
  private static String parts(byte[] file) throws Exception {
    StringBuilder all = new StringBuilder();
    try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(file))) {
      while (zip.getNextEntry() != null) {
        byte[] part = zip.readAllBytes();
        DocumentBuilderFactory.newDefaultInstance()
            .newDocumentBuilder()
            .parse(new ByteArrayInputStream(part));
        all.append(new String(part, StandardCharsets.UTF_8));
      }
    }
    return all.toString();
  }

  @Test
  void everyPageAndSheetHasTheLabel() throws Exception {
    Printable report = report("A line.", 200);
    List<String> pages = pages(PdfWriter.write(report));
    assertThat(pages).hasSizeGreaterThan(4);
    for (int i = 0; i < pages.size(); i++) {
      assertThat(pages.get(i))
          .contains(
              "Internal readiness assessment",
              ReportLabel.STATEMENT,
              "Page " + (i + 1) + " of " + pages.size());
    }
    String sheets = parts(XlsxWriter.write(report));
    assertThat(sheets.split(ReportLabel.STATEMENT, -1)).hasSize(3 + 1);
  }

  /** Addresses in the texts stay words: no file names anything a viewer would load (FR-REP-07). */
  @Test
  void noFileLoadsAnythingFromOutside() throws Exception {
    Printable report =
        report(
            "http://x.test/a.png <img src=\"http://x.test/b\"> =WEBSERVICE(\"http://x.test\")", 3);
    String sheets = parts(XlsxWriter.write(report));
    assertThat(sheets)
        .contains("http://x.test/a.png", "<Relationship ")
        .doesNotContain("TargetMode", "externalLink", "<hyperlink", "<drawing", "<img", "<f>");
    var targets = Pattern.compile("<Relationship [^>]*Target=\"([^\"]*)\"").matcher(sheets);
    assertThat(targets.results().map(m -> m.group(1)).toList())
        .isNotEmpty()
        .noneMatch(t -> t.contains("://"));
    // Keys with which a PDF opens, starts, sends or loads something.
    List<COSName> active =
        List.of(
            COSName.URI,
            COSName.A,
            COSName.AA,
            COSName.JS,
            COSName.JAVA_SCRIPT,
            COSName.getPDFName("OpenAction"),
            COSName.getPDFName("Launch"),
            COSName.getPDFName("GoToR"),
            COSName.getPDFName("SubmitForm"),
            COSName.getPDFName("EmbeddedFiles"),
            COSName.ANNOTS);
    try (var document = Loader.loadPDF(PdfWriter.write(report))) {
      int dictionaries = 0;
      for (var key : document.getDocument().getXrefTable().keySet()) {
        if (document.getDocument().getObjectFromPool(key).getObject() instanceof COSDictionary d) {
          dictionaries++;
          assertThat(d.keySet()).doesNotContainAnyElementsOf(active);
          // The content of a stream is named here if it lies in a file outside.
          if (d instanceof COSStream) {
            assertThat(d.containsKey(COSName.F)).isFalse();
          }
        }
      }
      assertThat(dictionaries).isGreaterThan(3);
    }
  }

  /** Nothing is lost at the end of a page or in a narrow column. */
  @Test
  void longTextIsShownInFull() throws Exception {
    StringBuilder words = new StringBuilder();
    for (int i = 0; i < 1500; i++) {
      words.append("w").append(i).append(' ');
    }
    String all = String.join(" ", pages(PdfWriter.write(report(words + "x".repeat(400), 1))));
    for (int i = 0; i < 1500; i += 7) {
      assertThat(all).contains("w" + i);
    }
    assertThat(all.replaceAll("\\s", "")).contains("x".repeat(60));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "=1+1",
        "+1",
        "-1",
        "@SUM(A1)",
        "  =1+1",
        "\t=1+1",
        "\n=1",
        "\u200b=1",
        "\u0000=1"
      })
  void formulasAreNeutralised(String text) throws Exception {
    assertThat(XlsxWriter.neutral(text)).startsWith("'");
    assertThat(parts(XlsxWriter.write(report(text, 1)))).doesNotContain("<f>", ">=", ">+", ">@");
  }

  @Test
  void harmlessTextStaysAsItIs() {
    assertThat(XlsxWriter.neutral("a = b - c")).isEqualTo("a = b - c");
    assertThat(XlsxWriter.neutral("x".repeat(40_000))).hasSize(32_767).contains("shortened");
  }

  @Test
  void foreignAndInvisibleCharactersAreHandled() throws Exception {
    String text =
        "\u00c4\u00f6 \u0394\u03bb \u0416\u044f \u0645\u0631 \u0928\u092e \u202egnp.exe\u0007 <&\"]]>";
    byte[] pdf = PdfWriter.write(report(text, 1));
    String shown = String.join(" ", pages(pdf));
    assertThat(shown)
        .contains("\u00c4\u00f6 \u0394\u03bb \u0416\u044f", PdfWriter.MISSING, "are marked with")
        .doesNotContain("\u0645", "\u202e", "\u0007");
    assertThat(parts(XlsxWriter.write(report(text, 1))))
        .contains("\u0645\u0631", "\u0928\u092e", "&lt;&amp;&quot;]]&gt;")
        .doesNotContain("\u202e", "\u0007");
    assertThat(String.join(" ", pages(PdfWriter.write(report("Plain", 1)))))
        .doesNotContain("are marked with");
  }

  /** Line breaks are cheap to store and expensive to print. */
  @Test
  void aPdfHasALimitedNumberOfPages() {
    Printable endless = report("a\n".repeat(60_000), 0);
    assertThatThrownBy(() -> PdfWriter.write(endless))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("too many pages");
    assertThat(XlsxWriter.write(endless)).isNotEmpty();
  }

  /** One company makes one file at a time; another one still gets its own meanwhile. */
  @Test
  void aCompanyCannotKeepTheOthersWaiting() throws Exception {
    ReportFiles files = new ReportFiles(tools.jackson.databind.json.JsonMapper.shared());
    Printable small = report("A line.", 1);
    UUID slow = UUID.randomUUID();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch end = new CountDownLatch(1);
    try (var threads = Executors.newFixedThreadPool(2)) {
      var first =
          threads.submit(() ->
              TenantContextHolder.callInTenant(
                  slow,
                  () ->
                      files.make(
                          "json",
                          () -> {
                            started.countDown();
                            try {
                              end.await();
                            } catch (InterruptedException e) {
                              throw new IllegalStateException(e);
                            }
                            return small;
                          })));
      started.await();
      var second =
          threads.submit(
              () -> TenantContextHolder.callInTenant(slow, () -> files.make("json", () -> small)));
      assertThat(
              TenantContextHolder.callInTenant(
                  UUID.randomUUID(), () -> files.make("json", () -> small)))
          .isNotEmpty();
      assertThat(second.isDone()).isFalse();
      end.countDown();
      assertThat(first.get()).isNotEmpty();
      assertThat(second.get()).isNotEmpty();
    }
  }
}
