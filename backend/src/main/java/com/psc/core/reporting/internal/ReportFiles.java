package com.psc.core.reporting.internal;

import com.psc.core.reporting.internal.ReportService.Printable;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Makes the files, two at a time and one for each company, so that downloads cannot use up the
 * memory of Core and one company cannot keep the others waiting.
 */
@Component
class ReportFiles {

  static final int AT_A_TIME = 2;
  private static final long WAIT = TimeUnit.SECONDS.toNanos(10);

  private final Set<UUID> running = new HashSet<>();
  private final JsonMapper json;

  ReportFiles(JsonMapper json) {
    this.json = json;
  }

  /** The report is read only once there is room, so a refused download is not audited as one. */
  byte[] make(String format, Supplier<Printable> report) {
    UUID tenant = TenantContextHolder.require().tenantId();
    enter(tenant);
    try {
      Printable p = report.get();
      return switch (format) {
        case "pdf" -> PdfWriter.write(p);
        case "xlsx" -> XlsxWriter.write(p);
        default -> json(p).getBytes(StandardCharsets.UTF_8);
      };
    } finally {
      synchronized (running) {
        running.remove(tenant);
        running.notifyAll();
      }
    }
  }

  private void enter(UUID tenant) {
    long until = System.nanoTime() + WAIT;
    synchronized (running) {
      while (running.size() >= AT_A_TIME || running.contains(tenant)) {
        long left = TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime());
        try {
          if (left > 0) {
            running.wait(left);
            continue;
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        throw new ApiException(
            HttpStatus.SERVICE_UNAVAILABLE, "REPORTS_BUSY", "Too many reports are being made");
      }
      running.add(tenant);
    }
  }

  /** The stored content goes out unchanged, so that its checksum can be computed again. */
  private String json(Printable p) {
    StringBuilder text = new StringBuilder("{\"label\":\"").append(p.label().code());
    text.append("\",\"statement\":\"").append(p.statement());
    text.append("\",\"reportId\":\"").append(p.reportId());
    text.append("\",\"approvedAt\":");
    text.append(p.approvedAt() == null ? "null" : "\"" + p.approvedAt().toInstant() + "\"");
    // The one part that says something new after a change: whether the sign-off still applies.
    text.append(",\"signOff\":").append(json.writeValueAsString(p.signOff()));
    text.append(",\"contentSha256\":\"").append(p.sha256());
    return text.append("\",\"content\":").append(p.contentJson()).append('}').toString();
  }
}
