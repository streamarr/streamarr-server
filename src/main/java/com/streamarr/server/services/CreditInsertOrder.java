package com.streamarr.server.services;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

/**
 * Every transaction inserts one credit table's rows by ascending source id, so concurrent saves
 * waiting on each other's ON CONFLICT keys cannot form a cycle. SQL that orders source ids must
 * compare them like {@link String#compareTo}, such as with {@code COLLATE "C"}.
 */
final class CreditInsertOrder {

  private CreditInsertOrder() {}

  /**
   * Returns {@code credits} in insert order. Checks every source id first, so a credit without one
   * throws {@link IllegalArgumentException} before any credit is inserted.
   */
  static <T> List<T> sortedBySourceId(
      Collection<T> credits, Function<T, String> sourceIdOf, String creditName) {
    credits.forEach(credit -> requireSourceId(sourceIdOf.apply(credit), creditName));

    return credits.stream().sorted(Comparator.comparing(sourceIdOf)).toList();
  }

  private static void requireSourceId(String sourceId, String creditName) {
    if (sourceId == null) {
      throw new IllegalArgumentException(creditName + " sourceId must not be null");
    }
  }
}
