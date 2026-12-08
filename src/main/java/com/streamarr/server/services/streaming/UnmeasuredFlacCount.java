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
 * ADR 0054's count of a FLAC encode that the server holds no measurement of, over media segments of
 * the target duration, in bits per second rounded up. The average is the encode's bitrate, 65 % of
 * its PCM bitrate, plus its framing. The peak is a segment that holds the full PCM bitrate over its
 * frames widened by one frame that the snap can move across an edge, plus that segment's framing.
 * Each segment carries the audio track's framing and each frame its own (SegmentFraming).
 */
record UnmeasuredFlacCount(long average, long peak) {

  /** The count of the session's audio when it is a FLAC encode, or empty for any other audio. */
  static Optional<UnmeasuredFlacCount> of(
      @NonNull AudioDecision audio, @NonNull Duration targetSegmentDuration) {
    var pcmBitrate = audio.pcmBitrate();
    if (pcmBitrate.isEmpty()) {
      return Optional.empty();
    }

    var seconds = DecimalSeconds.of(targetSegmentDuration);
    var encoded = EncodedAudioFrames.flac(audio.writtenSamples().orElseThrow());
    var frames = encoded.over(seconds, false);
    var averageFraming = SegmentFraming.trackBytes(BigInteger.ONE, frames);
    var peakFrames = frames.add(BigInteger.ONE);
    var peakPayloadBits =
        BigDecimal.valueOf(pcmBitrate.getAsLong()).multiply(encoded.secondsOf(peakFrames));
    var peakFramingBits =
        new BigDecimal(SegmentFraming.trackBytes(BigInteger.ONE, peakFrames).shiftLeft(3));
    return Optional.of(
        new UnmeasuredFlacCount(
            audio.bitrate() + bitsPerSecond(new BigDecimal(averageFraming.shiftLeft(3)), seconds),
            bitsPerSecond(peakPayloadBits.add(peakFramingBits), seconds)));
  }

  private static long bitsPerSecond(BigDecimal bits, BigDecimal seconds) {
    return bits.divide(seconds, 0, RoundingMode.CEILING).longValueExact();
  }
}
