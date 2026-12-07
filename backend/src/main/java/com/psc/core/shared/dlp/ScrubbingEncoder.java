package com.psc.core.shared.dlp;

import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import java.nio.charset.Charset;

/**
 * Log encoder that scrubs every formatted line (message, arguments, MDC and stack trace) with the
 * DLP rule set's log-scrubbing rules before it is written (ADR-0013, a secondary control behind the
 * DLP stage; the collector-side processor follows in 1.7). If the rule set cannot be loaded, lines
 * are withheld rather than written unscrubbed.
 */
public class ScrubbingEncoder extends PatternLayoutEncoder {

  static final String WITHHELD = "[log line withheld: DLP rule set unavailable]\n";

  private DlpRuleset rules;

  @Override
  public void start() {
    try {
      rules = DlpRuleset.packaged();
    } catch (IllegalStateException e) {
      addError("DLP rule set unavailable; log lines will be withheld", e);
      rules = null;
    }
    super.start();
  }

  @Override
  public byte[] encode(ILoggingEvent event) {
    Charset charset = getCharset() == null ? Charset.defaultCharset() : getCharset();
    if (rules == null) {
      return WITHHELD.getBytes(charset);
    }
    return rules.scrub(new String(super.encode(event), charset)).getBytes(charset);
  }
}
