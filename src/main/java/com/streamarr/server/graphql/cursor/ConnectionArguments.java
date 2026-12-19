package com.streamarr.server.graphql.cursor;

import com.streamarr.server.domain.pagination.PaginationDirection;
import com.streamarr.server.exceptions.InvalidPaginationArgumentException;
import com.streamarr.server.services.pagination.PaginationOptions;
import com.streamarr.server.services.pagination.PaginationService;
import graphql.schema.DataFetchingEnvironment;
import java.util.Objects;

/**
 * Reads the Relay connection arguments of a field and applies one default page size: a request that
 * names neither {@code first} nor {@code last} pages forward by the default, or backward from
 * {@code before} by the default when only that cursor is given.
 */
public final class ConnectionArguments {

  private ConnectionArguments() {}

  public static PaginationOptions paginationOptions(
      PaginationService paginationService, DataFetchingEnvironment dfe, int defaultPageSize) {
    Integer first = dfe.getArgument("first");
    var after = cursorArgument(dfe, "after");
    Integer last = dfe.getArgument("last");
    var before = cursorArgument(dfe, "before");
    if (onlyTheOtherSize(after, first, last) || onlyTheOtherSize(before, last, first)) {
      throw new InvalidPaginationArgumentException(
          "Page after a cursor with first and before a cursor with last.");
    }

    if (first == null && last == null && before != null) {
      return paginationService.getPaginationOptions(0, after, defaultPageSize, before);
    }

    if (first == null && last == null) {
      return paginationService.getPaginationOptions(defaultPageSize, after, 0, null);
    }

    var options =
        paginationService.getPaginationOptions(
            Objects.requireNonNullElse(first, 0),
            after,
            Objects.requireNonNullElse(last, 0),
            before);
    // The service reads a last of zero as no last, which would page forward.
    if (first == null && after == null) {
      return options.toBuilder().paginationDirection(PaginationDirection.REVERSE).build();
    }

    return options;
  }

  // The pager reads one way from a cursor, so it cannot take the far end of the rows beyond it.
  private static boolean onlyTheOtherSize(String cursor, Integer cursorsSize, Integer otherSize) {
    return cursor != null && cursorsSize == null && otherSize != null;
  }

  // The pagination service treats a blank cursor as none, which would restart the list.
  private static String cursorArgument(DataFetchingEnvironment dfe, String name) {
    String cursor = dfe.getArgument(name);
    if (cursor != null && cursor.isBlank()) {
      throw new InvalidCursorException("Cursor is blank.");
    }

    return cursor;
  }
}
