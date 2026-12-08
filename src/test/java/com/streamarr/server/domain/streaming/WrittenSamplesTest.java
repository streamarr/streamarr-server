package com.streamarr.server.domain.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Written Samples Tests")
class WrittenSamplesTest {

  // ADR 0054: at 48 kHz, stereo 16-bit PCM is 1,536 kb/s, which an unmeasured FLAC encode counts
  // at 65 %, and 7.1 24-bit PCM is 9,216 kb/s.
  @ParameterizedTest(name = "{0} Hz, {1} bits, {2} channels")
  @CsvSource({
    "48000, 16, 2, 1536000, 998400",
    "48000, 24, 8, 9216000, 5990400",
    "44100, 16, 2, 1411200, 917280"
  })
  @DisplayName(
      "Should count 65 percent of the PCM bitrate when the server has not measured the FLAC encode")
  void shouldCount65PercentOfThePcmBitrateWhenTheServerHasNotMeasuredTheFlacEncode(
      int sampleRateHz, int bitDepth, int channels, long pcmBitrate, long counted) {
    var samples = new WrittenSamples(sampleRateHz, bitDepth);

    assertThat(samples.pcmBitrate(channels)).isEqualTo(pcmBitrate);
    assertThat(samples.unmeasuredBitrate(channels)).isEqualTo(counted);
  }

  // 44,101 Hz × 16 bits × 2 channels is 1,411,232 b/s, and 65 % of it is 917,300.8 b/s.
  @Test
  @DisplayName("Should round the counted bitrate up when 65 percent of the PCM bitrate has a part")
  void shouldRoundTheCountedBitrateUpWhen65PercentOfThePcmBitrateHasAPart() {
    assertThat(new WrittenSamples(44_101, 16).unmeasuredBitrate(2)).isEqualTo(917_301L);
  }

  // ADR 0043: the worker's FLAC frames hold the sample rate ÷ 20, rounded down.
  @ParameterizedTest(name = "{0} Hz")
  @CsvSource({"48000, 2400", "44100, 2205", "22050, 1102", "96000, 4800"})
  @DisplayName("Should frame a twentieth of a second of samples, rounded down, in each FLAC frame")
  void shouldFrameATwentiethOfASecondOfSamplesRoundedDownInEachFlacFrame(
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
}
