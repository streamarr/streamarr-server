package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.WrittenSamples;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import lombok.NonNull;

/**
 * The frames that a session's audio encoder writes: frames of {@code frameSamples} at {@code
 * sampleRate}, after {@code primingSamples} of priming at the start of the stream.
 */
record EncodedAudioFrames(long frameSamples, long primingSamples, int sampleRate) {

  private static final int NANOSECOND_DIGITS = 9;

  private static final List<Integer> AAC_SAMPLE_RATES =
      List.of(
          7_350, 8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000, 64_000,
          88_200, 96_000);
  private static final List<Integer> AC3_SAMPLE_RATES = List.of(32_000, 44_100, 48_000);
  private static final String ALAC = "alac";

  /** The FFmpeg audio encoders that a session runs, by the codec that they encode. */
  private static final Map<String, AudioEncoder> AUDIO_ENCODERS =
      Map.of(
          "aac", new AudioEncoder(1_024, 1_024, AAC_SAMPLE_RATES),
          "ac3", new AudioEncoder(1_536, 256, AC3_SAMPLE_RATES),
          "eac3", new AudioEncoder(1_536, 256, AC3_SAMPLE_RATES),
          // Opus writes 960-sample frames at a fixed 48 kHz after 312 samples of priming (#503).
          "opus", new AudioEncoder(960, 312, List.of(48_000)));

  /**
   * The frames that the session's audio encoder writes at the rate it takes for the source's first
   * audio stream, or at a FLAC or ALAC encode's written rate. Empty for an encoder whose framing is
   * not known.
   */
  static Optional<EncodedAudioFrames> of(
      @NonNull AudioDecision audio, @NonNull OptionalInt sourceSampleRate) {
    var written = audio.writtenSamples();
    if (written.isPresent()) {
      return Optional.of(losslessFrames(audio.codec(), written.get()));
    }

    var encoder = Optional.ofNullable(audio.codec()).map(AUDIO_ENCODERS::get);
    if (encoder.isEmpty()) {
      return Optional.empty();
    }

    var rate = encoder.get().highestRate();
    if (sourceSampleRate.isPresent()) {
      rate = encoder.get().rateAtOrAbove(sourceSampleRate.getAsInt());
    }

    return Optional.of(
        new EncodedAudioFrames(encoder.get().frameSamples(), encoder.get().primingSamples(), rate));
  }

  // A lossless encode's frames at its written rate with no priming (#503): a FLAC encode's hold
  // the written rate ÷ 20 samples, an ALAC encode's hold 4,096.
  private static EncodedAudioFrames losslessFrames(String codec, WrittenSamples samples) {
    if (ALAC.equals(codec)) {
      return new EncodedAudioFrames(samples.alacFrameSamples(), 0, samples.sampleRateHz());
    }

    return new EncodedAudioFrames(samples.flacFrameSamples(), 0, samples.sampleRateHz());
  }

  /** The frames that cover this many seconds, with the priming samples when the stream starts. */
  BigInteger over(BigDecimal seconds, boolean startsTheStream) {
    var samples = seconds.multiply(BigDecimal.valueOf(sampleRate));
    if (startsTheStream) {
      samples = samples.add(BigDecimal.valueOf(primingSamples));
    }

    return samples
        .divide(BigDecimal.valueOf(frameSamples), 0, RoundingMode.CEILING)
        .toBigIntegerExact();
  }

  /** How long this many frames play, in seconds, rounded up to nanoseconds. */
  BigDecimal secondsOf(BigInteger frames) {
    return new BigDecimal(frames.multiply(BigInteger.valueOf(frameSamples)))
        .divide(BigDecimal.valueOf(sampleRate), NANOSECOND_DIGITS, RoundingMode.CEILING);
  }

  /**
   * An audio encoder that writes frames of {@code frameSamples} after {@code primingSamples} of
   * priming, at one of {@code sampleRates} in ascending order.
   */
  private record AudioEncoder(long frameSamples, long primingSamples, List<Integer> sampleRates) {

    int highestRate() {
      return sampleRates.getLast();
    }

    /** The lowest rate at or above the source's, or the highest rate below it. */
    int rateAtOrAbove(int sourceRate) {
      return sampleRates.stream()
          .filter(rate -> rate >= sourceRate)
          .findFirst()
          .orElseGet(this::highestRate);
    }
  }
}
