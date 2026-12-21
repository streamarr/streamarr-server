package com.streamarr.server.graphql.cursor;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.SortValue;
import com.streamarr.server.services.pagination.CursorSortValues;
import java.util.UUID;
import lombok.NonNull;

/** The JSON a position cursor carries, before Base64 encoding. */
record PositionCursorPayload(
    int version,
    @NonNull String list,
    @NonNull String scope,
    @NonNull ValueType type,
    @JsonInclude(JsonInclude.Include.NON_NULL) String value,
    @NonNull UUID item) {

  enum ValueType {
    ADDED,
    TEXT,
    INSTANT,
    DATE,
    NUMBER,
    ABSENT
  }

  static PositionCursorPayload of(int version, String list, String scope, Position position) {
    return switch (position.value()) {
      case SortValue.Added(var time, var title) ->
          new PositionCursorPayload(
              version,
              list,
              scope,
              ValueType.ADDED,
              (time == null ? "" : time) + "|" + title,
              position.itemId());
      case SortValue.OfText(var text) ->
          new PositionCursorPayload(version, list, scope, ValueType.TEXT, text, position.itemId());
      case SortValue.OfInstant(var instant) ->
          new PositionCursorPayload(
              version, list, scope, ValueType.INSTANT, instant.toString(), position.itemId());
      case SortValue.OfDate(var date) ->
          new PositionCursorPayload(
              version, list, scope, ValueType.DATE, date.toString(), position.itemId());
      case SortValue.OfNumber(var number) ->
          new PositionCursorPayload(
              version, list, scope, ValueType.NUMBER, Long.toString(number), position.itemId());
      case SortValue.Absent _ ->
          new PositionCursorPayload(
              version, list, scope, ValueType.ABSENT, null, position.itemId());
    };
  }

  /**
   * @throws IllegalArgumentException when the value cannot be read as its type
   * @throws NullPointerException when a type other than ABSENT carries no value
   */
  Position position() {
    var sortValue =
        switch (type) {
          case ADDED -> {
            var separator = value.indexOf('|');
            if (separator < 0 || value.indexOf('\0') >= 0) {
              throw new IllegalArgumentException("The Added cursor is missing a valid sort title.");
            }

            yield new SortValue.Added(
                separator == 0 ? null : CursorSortValues.readInstant(value.substring(0, separator)),
                value.substring(separator + 1));
          }

          case TEXT -> new SortValue.OfText(value);
          case INSTANT -> new SortValue.OfInstant(CursorSortValues.readInstant(value));
          case DATE -> new SortValue.OfDate(CursorSortValues.readDate(value));
          case NUMBER -> new SortValue.OfNumber(Long.parseLong(value));
          case ABSENT -> new SortValue.Absent();
        };
    return new Position(sortValue, item);
  }
}
