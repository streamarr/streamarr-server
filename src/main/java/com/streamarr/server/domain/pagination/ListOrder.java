package com.streamarr.server.domain.pagination;

import lombok.Builder;
import lombok.NonNull;

/**
 * How a list orders its rows: by sort value and ID. Added ties use ascending title and ID. Items
 * without a value sit where {@code absentValues} places them.
 */
@Builder
public record ListOrder(
    @NonNull SortValueKind valueKind,
    @NonNull SortDirection direction,
    @NonNull AbsentValuePlacement absentValues) {

  public static class ListOrderBuilder {
    ListOrderBuilder() {
      absentValues = AbsentValuePlacement.NOT_ALLOWED;
    }
  }

  /** Whether a row of this list can sort by {@code value}. */
  public boolean admits(SortValue value) {
    return switch (value) {
      case SortValue.Added _ -> valueKind == SortValueKind.ADDED;
      case SortValue.OfText _ -> valueKind == SortValueKind.TEXT;
      case SortValue.OfInstant _ -> valueKind == SortValueKind.INSTANT;
      case SortValue.OfDate _ -> valueKind == SortValueKind.DATE;
      case SortValue.OfNumber _ -> valueKind == SortValueKind.NUMBER;
      // Even an undated Added position carries its title.
      case SortValue.Absent _ ->
          valueKind != SortValueKind.ADDED && absentValues != AbsentValuePlacement.NOT_ALLOWED;
    };
  }
}
