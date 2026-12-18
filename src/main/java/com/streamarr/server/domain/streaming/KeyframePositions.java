package com.streamarr.server.domain.streaming;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import lombok.Builder;
import lombok.NonNull;

/**
 * The keyframes of a source's chosen video stream in decode-time order. Times count ticks of {@code
 * timeBaseNumerator / timeBaseDenominator} seconds.
 */
@Builder
public record KeyframePositions(
    int streamIndex,
    int timeBaseNumerator,
    int timeBaseDenominator,
    @NonNull KeyframePositionSource source,
    @NonNull List<KeyframePosition> keyframes) {

  public KeyframePositions {
    if (streamIndex < 0 || timeBaseNumerator <= 0 || timeBaseDenominator <= 0) {
      throw new IllegalArgumentException(
          "Keyframe positions need a stream index and a positive time base");
    }

    if (keyframes.isEmpty()) {
      throw new IllegalArgumentException("Keyframe positions need at least one keyframe");
    }

    keyframes = List.copyOf(keyframes);
  }

  /**
   * The time that this many ticks of the time base span, rounded to whole nanoseconds.
   *
   * @throws ArithmeticException when the time does not fit a {@link Duration}
   */
  public Duration timeOf(long ticks, @NonNull RoundingMode rounding) {
    var seconds =
        new BigDecimal(BigInteger.valueOf(ticks).multiply(BigInteger.valueOf(timeBaseNumerator)))
            .divide(
                BigDecimal.valueOf(timeBaseDenominator),
                DecimalSeconds.NANOSECOND_DIGITS,
                rounding);
    return DecimalSeconds.toDuration(seconds);
  }

  /**
   * A SHA-256 digest of the stream index, the time base and each keyframe's times, in unpadded
   * base64url. Positions from any source that hold the same keyframes share it.
   */
  public String fingerprint() {
    var digest = sha256();
    digest.update(
        ByteBuffer.allocate(Integer.BYTES * 3)
            .putInt(streamIndex)
            .putInt(timeBaseNumerator)
            .putInt(timeBaseDenominator)
            .array());
    var times = ByteBuffer.allocate(Long.BYTES * 2);
    for (var keyframe : keyframes) {
      times.clear();
      digest.update(
          times.putLong(keyframe.presentationTime()).putLong(keyframe.decodeTime()).array());
    }

    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest());
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required but unavailable", e);
    }
  }
}
