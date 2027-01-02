package com.psc.core.agentrun.internal;

import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.text.VisibleText;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.Guardrails;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Checks for model-written text that Core stores (rationale, justification, reasons): the output
 * sinks of ADR-0029. Refused, never rewritten: blank text, text the DLP rule set would change
 * (payment data, secrets), characters without a shape, links and markup (exfiltration by
 * rendering), and restricted vocabulary (G13).
 */
@Component
class TextChecks {

  private static final Pattern LINK =
      Pattern.compile(
          "(?i)(\\b(?:https?|ftp|file|data|javascript|vbscript|mailto)\\s*:|\\bwww\\.|//[a-z0-9])");
  private static final Pattern MARKUP = Pattern.compile("(<\\s*[a-zA-Z/!?])|(!\\[)|(\\]\\s*\\()");

  private final Guardrails guardrails;

  TextChecks(Guardrails guardrails) {
    this.guardrails = guardrails;
  }

  void require(String text) {
    if (text == null || text.isBlank()) {
      throw ApiException.of(
          HttpStatus.BAD_REQUEST,
          "INVALID_INPUT",
          "Text must not be blank",
          List.of(Map.of("code", "TEXT_BLANK", "message", "Text must not be blank")));
    }
    if (DlpRuleset.packaged().prohibited(text)) {
      throw rejected("TEXT_PROHIBITED_DATA", "Text contains data the DLP rules prohibit");
    }
    if (!VisibleText.of(text)
        .equals(text.replace("\r\n", "\n").replace('\r', '\n').replace('\t', ' '))) {
      throw rejected("TEXT_HIDDEN_CHARACTERS", "Text contains characters nobody can see");
    }
    if (LINK.matcher(text).find() || MARKUP.matcher(text).find()) {
      throw rejected("TEXT_LINK_OR_MARKUP", "Links and markup are not allowed in AI text");
    }
    List<Map<String, String>> violations = guardrails.freeText(text);
    if (!violations.isEmpty()) {
      throw ApiException.of(
          HttpStatus.UNPROCESSABLE_CONTENT,
          "GUARDRAIL_REJECTED",
          "Rejected by compliance guardrails",
          violations);
    }
  }

  static ApiException rejected(String code, String message) {
    return ApiException.of(
        HttpStatus.UNPROCESSABLE_CONTENT,
        "GUARDRAIL_REJECTED",
        "Rejected by compliance guardrails",
        List.of(Map.of("code", code, "message", message)));
  }
}
