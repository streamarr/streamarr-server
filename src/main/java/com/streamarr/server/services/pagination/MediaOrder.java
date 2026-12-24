package com.streamarr.server.services.pagination;

import com.streamarr.server.domain.pagination.OrderMediaBy;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.pagination.SortValue;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

@Builder
public record MediaOrder(
    @NonNull OrderMediaBy by,
    @NonNull SortDirection direction,
    @NonNull UUID itemId,
    Object value) {
  /** The order of a list position, for a list sorted {@code by} in {@code direction}. */
  public static MediaOrder at(OrderMediaBy by, SortDirection direction, Position position) {
    return builder()
        .by(by)
        .direction(direction)
        .itemId(position.itemId())
        .value(valueOf(position.value()))
        .build();
  }

  private static Object valueOf(SortValue value) {
    return switch (value) {
      case SortValue.Added added -> added;
      case SortValue.OfText(var text) -> text;
      case SortValue.OfInstant(var instant) -> instant;
      case SortValue.OfDate(var date) -> date;
      case SortValue.OfNumber(var number) -> number;
      case SortValue.Absent _ -> null;
    };
  }
}
