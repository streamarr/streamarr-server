package com.streamarr.server.graphql.cursor;

import com.streamarr.server.domain.pagination.PaginationDirection;
import com.streamarr.server.exceptions.InvalidPaginationArgumentException;
import com.streamarr.server.services.pagination.PaginationOptions;
import com.streamarr.server.services.pagination.PaginationService;
import graphql.schema.DataFetchingEnvironment;
import java.util.Objects;

/**
 * Reads a field's connection arguments: {@code first} with an optional {@code after}, or {@code
 * last} with an optional {@code before}, and any other mix fails. A missing size takes the default.
 */
public final class ConnectionArguments {

  private ConnectionArguments() {}

  public static PaginationOptions paginationOptions(
      PaginationService paginationService, DataFetchingEnvironment dfe, int defaultPageSize) {
    Integer first = dfe.getArgument("first");
    var after = cursorArgument(dfe, "after");
    Integer last = dfe.getArgument("last");
    var before = cursorArgument(dfe, "before");
    var backward = last != null || before != null;
    // The pager reads one way from a position, so it cannot apply a size from the other end.
    if (backward && (first != null || after != null)) {
      throw new InvalidPaginationArgumentException(
          "Page with first and an optional after, or with last and an optional before.");
    }

    if (!backward) {
      return paginationService.getPaginationOptions(
          Objects.requireNonNullElse(first, defaultPageSize), after, 0, null);
    }

    var options =
        paginationService.getPaginationOptions(
            0, null, Objects.requireNonNullElse(last, defaultPageSize), before);
    // The service reads a last of zero as no last, which would page forward.
    return options.toBuilder().paginationDirection(PaginationDirection.REVERSE).build();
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
