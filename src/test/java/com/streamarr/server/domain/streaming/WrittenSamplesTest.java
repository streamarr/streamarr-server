package com.streamarr.server.domain.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Written Samples Tests")
class WrittenSamplesTest {

  // ADR 0054: at 48 kHz, stereo 16-bit PCM is 1,536 kb/s, which an unmeasured FLAC encode counts
  // at 65 %, and 7.1 24-bit PCM is 9,216 kb/s.
  @ParameterizedTest(name = "{0}")
  @MethodSource("pcmBitratesAndTheirCounts")
  @DisplayName(
      "Should count 65 percent of the PCM bitrate when the server has not measured the FLAC encode")
  void shouldCount65PercentOfThePcmBitrateWhenTheServerHasNotMeasuredTheFlacEncode(
      UnmeasuredCount count) {
    var samples = count.samples();

    assertThat(samples.pcmBitrate(count.channels())).isEqualTo(count.pcmBitrate());
    assertThat(samples.unmeasuredBitrate(count.channels())).isEqualTo(count.counted());
  }

  static Stream<UnmeasuredCount> pcmBitratesAndTheirCounts() {
    return Stream.of(
        UnmeasuredCount.builder()
            .samples(new WrittenSamples(48_000, 16))
            .channels(2)
            .pcmBitrate(1_536_000L)
            .counted(998_400L)
            .build(),
        UnmeasuredCount.builder()
            .samples(new WrittenSamples(48_000, 24))
            .channels(8)
            .pcmBitrate(9_216_000L)
            .counted(5_990_400L)
            .build(),
        UnmeasuredCount.builder()
            .samples(new WrittenSamples(44_100, 16))
            .channels(2)
            .pcmBitrate(1_411_200L)
            .counted(917_280L)
            .build());
  }

  // 44,101 Hz × 16 bits × 2 channels is 1,411,232 b/s, and 65 % of it is 917,300.8 b/s.
  @Test
  @DisplayName("Should round the counted bitrate up when 65 percent of the PCM bitrate has a part")
  void shouldRoundTheCountedBitrateUpWhen65PercentOfThePcmBitrateHasAPart() {
    assertThat(new WrittenSamples(44_101, 16).unmeasuredBitrate(2)).isEqualTo(917_301L);
  }

  // ADR 0043: the worker's FLAC frames hold the sample rate ÷ 20, rounded down. At 20 Hz, the
  // lowest rate that the server counts, a frame holds one sample.
  @ParameterizedTest(name = "{0} Hz")
  @CsvSource({"48000, 2400", "44100, 2205", "22050, 1102", "96000, 4800", "20, 1"})
  @DisplayName(
      "Should hold a twentieth of a second of samples, rounded down, when the worker frames FLAC")
  void shouldHoldATwentiethOfASecondOfSamplesRoundedDownWhenTheWorkerFramesFlac(
      int sampleRateHz, int frameSamples) {
    assertThat(new WrittenSamples(sampleRateHz, 24).flacFrameSamples()).isEqualTo(frameSamples);
  }

  @ParameterizedTest(name = "{0} bits")
  @ValueSource(ints = {8, 20, 32})
  @DisplayName("Should refuse a bit depth when it is neither 16 nor 24 bits")
  void shouldRefuseABitDepthWhenItIsNeither16Nor24Bits(int bitDepth) {
    assertThatThrownBy(() -> new WrittenSamples(48_000, bitDepth))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("16 or 24 bits");
  }

  @ParameterizedTest(name = "{0} Hz")
  @ValueSource(ints = {0, 19})
  @DisplayName("Should refuse a sample rate when a FLAC frame at that rate holds no sample")
  void shouldRefuseASampleRateWhenAFlacFrameAtThatRateHoldsNoSample(int sampleRateHz) {
    assertThat(WrittenSamples.holdsAFlacFrame(sampleRateHz)).isFalse();
    assertThatThrownBy(() -> new WrittenSamples(sampleRateHz, 16))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("frames");
  }

  @Builder
  record UnmeasuredCount(
      @NonNull WrittenSamples samples, int channels, long pcmBitrate, long counted) {

    @Override
    public String toString() {
      return samples.sampleRateHz()
          + " Hz, "
          + samples.bitDepth()
          + " bits, "
          + channels
          + " channels";
    }
  }
}
