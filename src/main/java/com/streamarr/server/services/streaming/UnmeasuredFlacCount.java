package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.DecimalSeconds;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.Optional;
import lombok.NonNull;

/**
 * An unmeasured FLAC encode's count (#503) in bits per second, rounded up, over a target-duration
 * segment: on average its bitrate plus its framing, and at its peak its frames and one more that
 * the snap can move, each the largest frame that the encoder writes, plus their framing.
 */
record UnmeasuredFlacCount(long average, long peak) {

  /** The count of the session's audio when it is a FLAC encode, or empty for any other audio. */
  static Optional<UnmeasuredFlacCount> of(
      @NonNull AudioDecision audio, @NonNull Duration targetSegmentDuration) {
    var largestFrameBytes = audio.largestFlacFrameBytes();
    if (largestFrameBytes.isEmpty()) {
      return Optional.empty();
    }

    var seconds = DecimalSeconds.of(targetSegmentDuration);
    var frames = EncodedAudioFrames.flac(audio.writtenSamples().orElseThrow()).over(seconds, false);
    var averageFraming = SegmentFraming.trackBytes(BigInteger.ONE, frames);
    var peakFrames = frames.add(BigInteger.ONE);
    var peakBytes =
        peakFrames
            .multiply(BigInteger.valueOf(largestFrameBytes.getAsLong()))
            .add(SegmentFraming.trackBytes(BigInteger.ONE, peakFrames));
    return Optional.of(
        new UnmeasuredFlacCount(
            audio.bitrate() + bitsPerSecond(averageFraming, seconds),
            bitsPerSecond(peakBytes, seconds)));
  }

  private static long bitsPerSecond(BigInteger bytes, BigDecimal seconds) {
    return new BigDecimal(bytes.shiftLeft(3))
        .divide(seconds, 0, RoundingMode.CEILING)
        .longValueExact();
  }
}
