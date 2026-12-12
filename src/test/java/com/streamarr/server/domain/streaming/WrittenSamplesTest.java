package com.streamarr.server.domain.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Written Samples Tests")
class WrittenSamplesTest {

  @ParameterizedTest(name = "{0} Hz, {1} channels")
  @CsvSource({
    "48000, 2, 960000",
    "96000, 2, 1920000",
    "44100, 2, 882000",
    "44101, 2, 882020",
    "48000, 6, 2880000",
    "48000, 8, 3840000",
    "48000000, 8, 3840000000"
  })
  @DisplayName("Should count ten bits per output sample per channel when writing either depth")
  void shouldCountTenBitsPerOutputSamplePerChannelWhenWritingEitherDepth(
      int sampleRateHz, int channels, long expected) {
    assertThat(new WrittenSamples(sampleRateHz, 16).averageBitrate(channels)).isEqualTo(expected);
    assertThat(new WrittenSamples(sampleRateHz, 24).averageBitrate(channels)).isEqualTo(expected);
  }

  // The worker's FLAC frames hold the sample rate ÷ 20, rounded down (#503). At 20 Hz, the lowest
  // rate that the server counts, a frame holds one sample.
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
}
