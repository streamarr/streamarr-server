package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.streaming.Fraction;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;

// Reads nullable columns as optionals. A CHECK constraint keeps both columns of a duration or a
// fraction NULL together.
final class NullableColumns {

  private NullableColumns() {}

  static OptionalInt toOptionalInt(Integer value) {
    return value == null ? OptionalInt.empty() : OptionalInt.of(value);
  }

  static OptionalLong toOptionalLong(Long value) {
    return value == null ? OptionalLong.empty() : OptionalLong.of(value);
  }

  static OptionalDouble toOptionalDouble(Double value) {
    return value == null ? OptionalDouble.empty() : OptionalDouble.of(value);
  }

  static Optional<Duration> toDuration(Long seconds, Integer nanos) {
    return seconds == null ? Optional.empty() : Optional.of(Duration.ofSeconds(seconds, nanos));
  }

  static Optional<Fraction> toFraction(Integer numerator, Integer denominator) {
    return numerator == null ? Optional.empty() : Optional.of(new Fraction(numerator, denominator));
  }
}
