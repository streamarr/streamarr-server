package com.streamarr.server.services.pagination;

import com.streamarr.server.domain.pagination.ListOrder;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.SortValue;
import com.streamarr.server.domain.pagination.SortValueKind;
import java.time.Instant;
import java.time.LocalDate;
import java.util.function.Function;

public final class MediaOrderKey {
  private MediaOrderKey() {}

  public static String encode(MediaOrder order) {
    var by = order.by();
    return OrderKey.encode(
        ListOrder.builder()
            .valueKind(by.getValueKind())
            .direction(order.direction())
            .absentValues(by.getAbsentValues())
            .build(),
        new Position(sortValue(by.getValueKind(), order.value()), order.itemId()));
  }

  private static SortValue sortValue(SortValueKind kind, Object value) {
    if (value instanceof SortValue.Added added) {
      return added;
    }

    Function<String, SortValue> parse =
        switch (kind) {
          case TEXT -> SortValue.OfText::new;
          case INSTANT -> text -> new SortValue.OfInstant(Instant.parse(text));
          case DATE -> text -> new SortValue.OfDate(LocalDate.parse(text));
          case NUMBER -> text -> new SortValue.OfNumber(Long.parseLong(text));
          case ADDED ->
              throw new IllegalArgumentException("ADDED requires an added time and sort title");
        };
    return value == null ? new SortValue.Absent() : parse.apply(value.toString());
  }
}
