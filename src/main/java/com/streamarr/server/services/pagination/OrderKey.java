package com.streamarr.server.services.pagination;

import com.streamarr.server.domain.pagination.AbsentValuePlacement;
import com.streamarr.server.domain.pagination.ListOrder;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.pagination.SortValue;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

/**
 * The order key of a position in a list: keys from one list compare as ascending ASCII strings in
 * the list's order, ties included.
 */
public final class OrderKey {
  private OrderKey() {}

  public static String encode(ListOrder order, Position position) {
    return switch (position.value()) {
      case SortValue.Added added -> addedKey(order.direction(), added, position.itemId());
      case SortValue.OfText(var text) -> valueKey(order, position, terminated(text));
      case SortValue.OfInstant(var instant) -> valueKey(order, position, timestamp(instant));
      case SortValue.OfDate(var date) -> valueKey(order, position, number(date.toEpochDay()));
      case SortValue.OfNumber(var number) -> valueKey(order, position, number(number));
      case SortValue.Absent _ -> valueKey(order, position, new byte[0]);
    };
  }

  private static String valueKey(ListOrder order, Position position, byte[] value) {
    var payload = withItemId(value, position.itemId());
    if (order.direction() == SortDirection.DESC) {
      invert(payload);
    }

    var absentFirst =
        order.direction() == SortDirection.DESC
            && order.absentValues() != AbsentValuePlacement.LAST;
    var absent = position.value() instanceof SortValue.Absent;
    var prefix = absent == absentFirst ? "0" : "1";
    return "1:" + prefix + HexFormat.of().formatHex(payload);
  }

  private static String addedKey(SortDirection direction, SortValue.Added added, UUID itemId) {
    var bytes = new ByteArrayOutputStream();
    bytes.write(added.time() == null ? 1 : 0);
    bytes.writeBytes(addedTime(added.time(), direction));
    bytes.writeBytes(terminated(added.title()));
    return "2:" + HexFormat.of().formatHex(withItemId(bytes.toByteArray(), itemId));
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

  private static byte[] withItemId(byte[] value, UUID itemId) {
    return ByteBuffer.allocate(value.length + 16)
        .put(value)
        .putLong(itemId.getMostSignificantBits())
        .putLong(itemId.getLeastSignificantBits())
        .array();
  }

  private static byte[] terminated(String value) {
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
}
