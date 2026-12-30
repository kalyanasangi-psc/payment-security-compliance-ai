package com.psc.core.shared.web;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/** Opaque keyset cursors. Malformed cursors are rejected with 400. */
public final class Cursors {

  public static final int DEFAULT_LIMIT = 50;
  public static final int MAX_LIMIT = 200;
  private static final long LAST_DAY = LocalDate.of(9999, 12, 31).toEpochDay();

  private Cursors() {}

  public static String encode(String value) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(value.getBytes(StandardCharsets.UTF_8));
  }

  public static Optional<UUID> decodeUuid(String cursor) {
    return decode(cursor).map(Cursors::parseUuid);
  }

  public static Optional<Long> decodeLong(String cursor) {
    return decode(cursor).map(Cursors::parseLong);
  }

  /** A day as its number since 1970; Java reads days that PostgreSQL refuses. */
  public static Optional<LocalDate> decodeDay(String cursor) {
    return decodeLong(cursor)
        .map(day -> {
          if (day < 0 || day > LAST_DAY) {
            throw invalid();
          }
          return LocalDate.ofEpochDay(day);
        });
  }

  public static int limit(Integer requested) {
    if (requested == null) {
      return DEFAULT_LIMIT;
    }
    if (requested < 1 || requested > MAX_LIMIT) {
      throw ApiException.badRequest("INVALID_LIMIT", "limit must be between 1 and 200");
    }
    return requested;
  }

  public static Optional<String> decode(String cursor) {
    if (cursor == null) {
      return Optional.empty();
    }
    if (cursor.length() > 512) {
      throw invalid();
    }
    try {
      return Optional.of(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8));
    } catch (IllegalArgumentException e) {
      throw invalid();
    }
  }

  /** The last row of a page ordered by time and id. */
  public record TimeKey(OffsetDateTime time, UUID id) {}

  public static String encode(OffsetDateTime time, UUID id) {
    return encode(time + "|" + id);
  }

  public static Optional<TimeKey> decodeTimeKey(String cursor) {
    return decode(cursor).map(Cursors::parseTimeKey);
  }

  private static TimeKey parseTimeKey(String value) {
    String[] parts = value.split("\\|", -1);
    if (parts.length != 2) {
      throw invalid();
    }
    try {
      OffsetDateTime time = OffsetDateTime.parse(parts[0]);
      if (time.getYear() < 1970 || time.getYear() > 9999) {
        throw invalid(); // Java reads years that PostgreSQL refuses.
      }
      return new TimeKey(time, UUID.fromString(parts[1]));
    } catch (DateTimeParseException | IllegalArgumentException e) {
      throw invalid();
    }
  }

  /** The last row of a page ordered by date and id. */
  public record DateKey(LocalDate date, UUID id) {}

  public static Optional<DateKey> decodeDateKey(String cursor) {
    return decode(cursor).map(Cursors::parseDateKey);
  }

  private static DateKey parseDateKey(String value) {
    String[] parts = value.split("\\|", -1);
    if (parts.length != 2) {
      throw invalid();
    }
    try {
      LocalDate date = LocalDate.parse(parts[0]);
      if (date.getYear() < 1970 || date.getYear() > 9999) {
        throw invalid();
      }
      return new DateKey(date, UUID.fromString(parts[1]));
    } catch (DateTimeParseException | IllegalArgumentException e) {
      throw invalid();
    }
  }

  private static UUID parseUuid(String value) {
    try {
      return UUID.fromString(value);
    } catch (IllegalArgumentException e) {
      throw invalid();
    }
  }

  private static long parseLong(String value) {
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException e) {
      throw invalid();
    }
  }

  private static ApiException invalid() {
    return ApiException.badRequest("INVALID_CURSOR", "cursor is not valid");
  }
}
