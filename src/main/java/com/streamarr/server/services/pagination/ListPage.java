package com.streamarr.server.services.pagination;

import com.streamarr.server.domain.pagination.Row;
import java.util.List;
import java.util.function.Function;
import lombok.NonNull;

/** One page of a list in list order, and whether rows exist on either side of it. */
public record ListPage<T>(
    @NonNull List<Row<T>> rows, boolean hasNextPage, boolean hasPreviousPage) {

  /** A page without rows or neighbours, for a list the caller may not read. */
  public static <T> ListPage<T> empty() {
    return new ListPage<>(List.of(), false, false);
  }

  /** The same page with each item replaced, keeping every row's position. */
  public <U> ListPage<U> map(Function<T, U> mapper) {
    return new ListPage<>(
        rows.stream().map(row -> row.map(mapper)).toList(), hasNextPage, hasPreviousPage);
  }
}
