package com.streamarr.server.services.streaming;

import com.google.protobuf.ProtocolMessageEnum;
import java.util.EnumSet;
import java.util.Optional;

/**
 * Pairs each constant of a Java enum with the protobuf enum value of the same name after the
 * protobuf enum's prefix, as {@code KEYFRAMES_UNKNOWN} pairs with {@code
 * DECISION_REASON_KEYFRAMES_UNKNOWN}.
 */
final class ProtobufEnums {

  private static final String UNSPECIFIED = "UNSPECIFIED";

  private ProtobufEnums() {}

  static <P extends Enum<P> & ProtocolMessageEnum> P toProtobuf(Enum<?> constant, Class<P> type) {
    return Enum.valueOf(type, prefixOf(type.getEnumConstants()[0]) + constant.name());
  }

  /** Empty for the unspecified value, and for a value that a newer server instance added. */
  static <P extends Enum<P> & ProtocolMessageEnum, E extends Enum<E>> Optional<E> fromProtobuf(
      P value, Class<E> type) {
    var prefix = prefixOf(value);
    if (!value.name().startsWith(prefix)) {
      return Optional.empty();
    }

    var name = value.name().substring(prefix.length());
    return EnumSet.allOf(type).stream()
        .filter(constant -> constant.name().equals(name))
        .findFirst();
  }

  static <P extends Enum<P> & ProtocolMessageEnum, E extends Enum<E>> E requiredFromProtobuf(
      P value, Class<E> type) {
    return fromProtobuf(value, type)
        .orElseThrow(
            () ->
                new IllegalArgumentException(
                    "The message names no known " + type.getSimpleName() + ": " + value.name()));
  }

  // Buf's STANDARD lint names the zero value of every enum after the enum, ending in UNSPECIFIED.
  private static String prefixOf(ProtocolMessageEnum value) {
    var unspecified = value.getDescriptorForType().findValueByNumber(0).getName();
    return unspecified.substring(0, unspecified.length() - UNSPECIFIED.length());
  }
}
