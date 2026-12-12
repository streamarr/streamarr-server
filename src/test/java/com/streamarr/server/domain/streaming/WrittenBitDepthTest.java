package com.streamarr.server.domain.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fixtures.ProbeFixture;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The bit depth at which a FLAC encode writes a stream (#503): a lossless integer stream keeps
 * every sample at 16 or 24 bits, floating-point or 32-bit samples are cut to 24 bits, and decoded
 * lossy audio writes 16 bits. Without a probed depth, the codec decides.
 */
@Tag("UnitTest")
@DisplayName("Written Bit Depth Tests")
class WrittenBitDepthTest {

  @ParameterizedTest(name = "{0}")
  @MethodSource("losslessIntegerStreamsWithAProbedDepth")
  @DisplayName(
      "Should keep every sample at 16 or 24 bits when a lossless stream has a probed integer depth")
  void shouldKeepEverySampleAt16Or24BitsWhenALosslessStreamHasAProbedIntegerDepth(
      DepthCase depthCase) {
    assertThat(WrittenBitDepth.of(depthCase.stream())).isEqualTo(depthCase.writtenDepth());
  }

  static Stream<DepthCase> losslessIntegerStreamsWithAProbedDepth() {
    return Stream.of(
        DepthCase.builder().scenario("16-bit PCM").stream(
                stream("pcm_s16le").bitDepth(OptionalInt.of(16)).build())
            .writtenDepth(16)
            .build(),
        DepthCase.builder().scenario("12-bit FLAC").stream(
                stream("flac").bitDepth(OptionalInt.of(12)).build())
            .writtenDepth(16)
            .build(),
        DepthCase.builder().scenario("16-bit ALAC").stream(
                stream("alac").bitDepth(OptionalInt.of(16)).build())
            .writtenDepth(16)
            .build(),
        DepthCase.builder().scenario("16-bit MLP").stream(
                stream("mlp").bitDepth(OptionalInt.of(16)).build())
            .writtenDepth(16)
            .build(),
        DepthCase.builder().scenario("20-bit FLAC").stream(
                stream("flac").bitDepth(OptionalInt.of(20)).build())
            .writtenDepth(24)
            .build(),
        DepthCase.builder().scenario("24-bit TrueHD").stream(
                stream("truehd").bitDepth(OptionalInt.of(24)).build())
            .writtenDepth(24)
            .build(),
        DepthCase.builder().scenario("24-bit DTS-HD MA").stream(
                dts("DTS-HD MA").bitDepth(OptionalInt.of(24)).build())
            .writtenDepth(24)
            .build(),
        DepthCase.builder().scenario("16-bit DTS-HD MA with DTS:X").stream(
                dts("DTS-HD MA + DTS:X").bitDepth(OptionalInt.of(16)).build())
            .writtenDepth(16)
            .build());
  }

  // Float or 32-bit PCM is cut to 24 bits and is not lossless (#503).
  @ParameterizedTest(name = "{0}")
  @MethodSource("floatingPointAnd32BitStreams")
  @DisplayName("Should write 24 bits when a lossless stream holds floating-point or 32-bit samples")
  void shouldWrite24BitsWhenALosslessStreamHoldsFloatingPointOr32BitSamples(DepthCase depthCase) {
    assertThat(WrittenBitDepth.of(depthCase.stream())).isEqualTo(24);
  }

  static Stream<DepthCase> floatingPointAnd32BitStreams() {
    return Stream.of(
        DepthCase.builder().scenario("32-bit integer PCM").stream(
                stream("pcm_s32le").bitDepth(OptionalInt.of(32)).build())
            .build(),
        DepthCase.builder().scenario("32-bit float PCM").stream(
                sampleFormat(stream("pcm_f32le").bitDepth(OptionalInt.of(32)), "flt"))
            .build(),
        DepthCase.builder().scenario("planar 64-bit float PCM").stream(
                sampleFormat(stream("pcm_f64le").bitDepth(OptionalInt.of(64)), "dblp"))
            .build(),
        DepthCase.builder().scenario("16-bit float PCM").stream(
                sampleFormat(stream("pcm_f16le").bitDepth(OptionalInt.of(16)), "fltp"))
            .build(),
        DepthCase.builder().scenario("float PCM without a probed depth").stream(
                sampleFormat(stream("pcm_f32le"), "dbl"))
            .build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("losslessStreamsWithoutAProbedDepth")
  @DisplayName("Should follow the source codec when the probe gives a lossless stream no bit depth")
  void shouldFollowTheSourceCodecWhenTheProbeGivesALosslessStreamNoBitDepth(DepthCase depthCase) {
    assertThat(WrittenBitDepth.of(depthCase.stream())).isEqualTo(depthCase.writtenDepth());
  }

  static Stream<DepthCase> losslessStreamsWithoutAProbedDepth() {
    return Stream.of(
        DepthCase.builder().scenario("pcm_s16le").stream(stream("pcm_s16le").build())
            .writtenDepth(16)
            .build(),
        DepthCase.builder().scenario("pcm_s16be").stream(stream("pcm_s16be").build())
            .writtenDepth(16)
            .build(),
        DepthCase.builder().scenario("pcm_u16le").stream(stream("pcm_u16le").build())
            .writtenDepth(16)
            .build(),
        DepthCase.builder().scenario("pcm_s24le").stream(stream("pcm_s24le").build())
            .writtenDepth(24)
            .build(),
        DepthCase.builder().scenario("TrueHD").stream(stream("truehd").build())
            .writtenDepth(24)
            .build(),
        DepthCase.builder().scenario("FLAC").stream(stream("flac").build())
            .writtenDepth(24)
            .build(),
        DepthCase.builder().scenario("ALAC").stream(stream("alac").build())
            .writtenDepth(24)
            .build(),
        DepthCase.builder().scenario("DTS-HD MA").stream(dts("DTS-HD MA").build())
            .writtenDepth(24)
            .build());
  }

  @Test
  @DisplayName("Should write 24 bits when the probe gives WavPack no depth or sample format")
  void shouldWrite24BitsWhenTheProbeGivesWavPackNoDepthOrSampleFormat() {
    assertThat(WrittenBitDepth.of(stream("wavpack").build())).isEqualTo(24);
  }

  // Decoded lossy audio writes 16 bits with TPDF dither, whatever depth the probe gives (#503).
  @ParameterizedTest(name = "{0}")
  @MethodSource("lossyStreams")
  @DisplayName("Should write 16 bits when the stream is lossy")
  void shouldWrite16BitsWhenTheStreamIsLossy(DepthCase depthCase) {
    assertThat(WrittenBitDepth.of(depthCase.stream())).isEqualTo(16);
  }

  static Stream<DepthCase> lossyStreams() {
    return Stream.of(
        DepthCase.builder().scenario("AAC with float samples").stream(
                sampleFormat(stream("aac"), "fltp"))
            .build(),
        DepthCase.builder().scenario("AC-3").stream(stream("ac3").build()).build(),
        DepthCase.builder().scenario("E-AC-3 that reports 24 bits").stream(
                stream("eac3").bitDepth(OptionalInt.of(24)).build())
            .build(),
        DepthCase.builder().scenario("DTS core that reports 24 bits").stream(
                dts("DTS").bitDepth(OptionalInt.of(24)).build())
            .build(),
        DepthCase.builder().scenario("DTS-HD HRA").stream(
                dts("DTS-HD HRA").bitDepth(OptionalInt.of(24)).build())
            .build(),
        DepthCase.builder().scenario("DTS without a profile").stream(
                stream("dts").bitDepth(OptionalInt.of(24)).build())
            .build(),
        DepthCase.builder().scenario("Opus").stream(stream("opus").build()).build(),
        DepthCase.builder().scenario("MP3").stream(stream("mp3").build()).build(),
        DepthCase.builder().scenario("a stream without a codec").stream(
                StreamInfo.builder()
                    .index(1)
                    .codecType("audio")
                    .codec(Optional.empty())
                    .bitDepth(OptionalInt.of(24))
                    .build())
            .build());
  }

  private static StreamInfo.StreamInfoBuilder stream(String codec) {
    return ProbeFixture.audioStreamBuilder(codec).index(1);
  }

  private static StreamInfo.StreamInfoBuilder dts(String profile) {
    return stream("dts").audioProfile(Optional.of(profile));
  }

  private static StreamInfo sampleFormat(StreamInfo.StreamInfoBuilder stream, String format) {
    return stream
        .audioProperties(
            Optional.of(AudioStreamProperties.builder().sampleFormat(Optional.of(format)).build()))
        .build();
  }

  @Builder
  record DepthCase(String scenario, StreamInfo stream, int writtenDepth) {

    @Override
    public String toString() {
      return scenario;
    }
  }
}
