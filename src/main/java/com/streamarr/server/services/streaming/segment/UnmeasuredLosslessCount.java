package com.streamarr.server.services.streaming.segment;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.DecimalSeconds;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import lombok.NonNull;

/**
 * An unmeasured lossless encode's count (#503) in bits per second, rounded up, over a
 * target-duration segment: its bitrate plus its framing on average, and at its peak one more frame
 * than the segment holds, each the encoder's largest frame plus its framing.
 */
public record UnmeasuredLosslessCount(long average, long peak) {

  /**
   * The count of the session's audio when it is a lossless encode, or empty for any other audio.
   */
  static Optional<UnmeasuredLosslessCount> of(
      @NonNull AudioDecision audio, @NonNull Duration targetSegmentDuration) {
    var largestFrameBytes = audio.largestLosslessFrameBytes();
    if (largestFrameBytes.isEmpty()) {
      return Optional.empty();
    }

    var seconds = DecimalSeconds.of(targetSegmentDuration);
    var frames =
        EncodedAudioFrames.of(audio, OptionalInt.empty()).orElseThrow().over(seconds, false);
    var averageFraming = SegmentFraming.trackBytes(BigInteger.ONE, frames);
    var peakFrames = frames.add(BigInteger.ONE);
    var peakBytes =
        peakFrames
            .multiply(BigInteger.valueOf(largestFrameBytes.getAsLong()))
            .add(SegmentFraming.trackBytes(BigInteger.ONE, peakFrames));
    return Optional.of(
        new UnmeasuredLosslessCount(
            audio.bitrate() + bitsPerSecond(averageFraming, seconds),
            bitsPerSecond(peakBytes, seconds)));
  }

  private static long bitsPerSecond(BigInteger bytes, BigDecimal seconds) {
    return new BigDecimal(bytes.shiftLeft(3))
        .divide(seconds, 0, RoundingMode.CEILING)
        .longValueExact();
  }
}
