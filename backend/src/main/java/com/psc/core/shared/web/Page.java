package com.psc.core.shared.web;

import java.util.List;

/** Cursor page: {@code nextCursor} is null on the last page. */
public record Page<T>(List<T> items, String nextCursor) {

  public Page {
    items = List.copyOf(items);
  }
}
