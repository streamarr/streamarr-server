package com.streamarr.server.domain.pagination;

import java.util.function.Function;
import lombok.NonNull;

/** A listed item and where it sits in its list. */
public record Row<T>(@NonNull T item, @NonNull Position position) {

  /** The same row with its item replaced. */
  public <U> Row<U> map(Function<T, U> mapper) {
    return new Row<>(mapper.apply(item), position);
  }
}
