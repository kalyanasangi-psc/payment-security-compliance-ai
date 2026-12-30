package com.psc.core.shared.web;

import com.psc.core.shared.persistence.DatabaseRefusals;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** Maps exceptions to problem+json. Never exposes stack traces or internal messages. */
@RestControllerAdvice
public class ProblemHandler {

  private static final Logger LOG = LoggerFactory.getLogger(ProblemHandler.class);

  @ExceptionHandler(ApiException.class)
  ResponseEntity<ProblemDetail> api(ApiException e) {
    ResponseEntity<ProblemDetail> response = respond(e.status(), e.code(), e.getMessage());
    if (!e.violations().isEmpty()) {
      response.getBody().setProperty("violations", e.violations());
    }
    e.properties().forEach((name, value) -> response.getBody().setProperty(name, value));
    if (e.properties().get("retryAfterSeconds") instanceof Long seconds) {
      return ResponseEntity.status(response.getStatusCode())
          .headers(response.getHeaders())
          .header(HttpHeaders.RETRY_AFTER, seconds.toString())
          .body(response.getBody());
    }
    return response;
  }

  @ExceptionHandler({
    MethodArgumentNotValidException.class,
    HandlerMethodValidationException.class,
    HttpMessageNotReadableException.class,
    MissingRequestHeaderException.class,
    // Not its parent class: that also covers faults of our own, which stay 500.
    MissingServletRequestParameterException.class,
    MethodArgumentTypeMismatchException.class
  })
  ResponseEntity<ProblemDetail> invalid(Exception e) {
    return respond(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "The request is not valid");
  }

  @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
  ResponseEntity<ProblemDetail> mediaType(Exception e) {
    return respond(
        HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", "Unsupported media type");
  }

  @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
  ResponseEntity<ProblemDetail> method(Exception e) {
    return respond(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "Method not allowed");
  }

  @ExceptionHandler(NoResourceFoundException.class)
  ResponseEntity<ProblemDetail> noResource(Exception e) {
    return respond(HttpStatus.NOT_FOUND, "NOT_FOUND", "Resource not found");
  }

  /** Lock timeouts and deadlock victims: the client retries (never a 500, re-review N1). */
  @ExceptionHandler(org.springframework.dao.PessimisticLockingFailureException.class)
  ResponseEntity<ProblemDetail> lock(Exception e) {
    // State only, never the message (it can carry SQL or values): contention must be visible.
    LOG.warn(
        "Database lock not available (sqlState={}, correlationId={})",
        DatabaseRefusals.sqlState(e),
        CorrelationId.current());
    return respond(
        HttpStatus.CONFLICT, "CONCURRENT_UPDATE", "A concurrent change interfered; retry");
  }

  /**
   * A lock wait that hit {@code lock_timeout} (SQLSTATE 55P03). Spring's default translator (no
   * {@code sql-error-codes.xml}) leaves it uncategorized, so it is matched by state here; other
   * database failures, including statement timeouts (57014), stay 500.
   */
  @ExceptionHandler(org.springframework.dao.DataAccessException.class)
  ResponseEntity<ProblemDetail> database(org.springframework.dao.DataAccessException e) {
    if (DatabaseRefusals.lockNotAvailable(e)) {
      return lock(e);
    }
    return unexpected(e);
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<ProblemDetail> unexpected(Exception e) {
    LOG.error("Unhandled exception (correlationId={})", CorrelationId.current(), e);
    return respond(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Unexpected error");
  }

  private static ResponseEntity<ProblemDetail> respond(
      HttpStatus status, String code, String detail) {
    return ResponseEntity.status(status)
        .contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON)
        .body(ProblemWriter.problem(status, code, detail));
  }
}
