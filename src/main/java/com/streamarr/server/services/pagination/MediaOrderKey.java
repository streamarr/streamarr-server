package com.streamarr.server.services.pagination;

import com.streamarr.server.domain.pagination.OrderMediaBy;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.pagination.SortValue;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.function.Function;

public final class MediaOrderKey {
  private MediaOrderKey() {}

  public static String encode(MediaOrder order) {
    var bytes = new ByteArrayOutputStream();
    if (order.value() instanceof SortValue.Added(var time, var title)) {
      bytes.write(time == null ? 1 : 0);
      bytes.writeBytes(addedTime(time, order.direction()));
      bytes.writeBytes(terminatedTitle(title));
    } else {
      bytes.writeBytes(valueBytes(order));
    }

    bytes.writeBytes(
        ByteBuffer.allocate(16)
            .putLong(order.itemId().getMostSignificantBits())
            .putLong(order.itemId().getLeastSignificantBits())
            .array());
    var payload = bytes.toByteArray();
    if (order.value() instanceof SortValue.Added) {
      return "2:" + HexFormat.of().formatHex(payload);
    }

    if (order.direction() == SortDirection.DESC) {
      invert(payload);
    }

    var nullsFirst = order.direction() == SortDirection.DESC && order.by() == OrderMediaBy.TITLE;
    var prefix = (order.value() == null) == nullsFirst ? "0" : "1";
    return "1:" + prefix + HexFormat.of().formatHex(payload);
  }

  private static byte[] valueBytes(MediaOrder order) {
    Function<String, byte[]> encode =
        switch (order.by()) {
          case TITLE -> MediaOrderKey::terminatedTitle;
          case RUNTIME -> value -> number(Long.parseLong(value));
          case RELEASE_DATE -> value -> number(LocalDate.parse(value).toEpochDay());
          case LAST_WATCHED -> value -> timestamp(Instant.parse(value));
          case ADDED ->
              throw new IllegalArgumentException("ADDED requires an added time and sort title");
        };
    return order.value() == null ? new byte[0] : encode.apply(order.value().toString());
  }

  private static byte[] terminatedTitle(String value) {
    var bytes = value.getBytes(StandardCharsets.UTF_8);
    return Arrays.copyOf(bytes, bytes.length + 1);
  }

  private static byte[] number(long value) {
    return ByteBuffer.allocate(8).putLong(value ^ Long.MIN_VALUE).array();
  }

  private static byte[] timestamp(Instant value) {
    return ByteBuffer.allocate(12)
        .putLong(value.getEpochSecond() ^ Long.MIN_VALUE)
        .putInt(value.getNano())
        .array();
  }

  private static void invert(byte[] bytes) {
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = (byte) ~bytes[i];
    }
  }

  private static byte[] addedTime(Instant time, SortDirection direction) {
    if (time == null) {
      return new byte[0];
    }

    var stamp = timestamp(time);
    if (direction == SortDirection.DESC) {
      invert(stamp);
    }

    return stamp;
  }
}
