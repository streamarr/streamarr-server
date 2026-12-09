package com.streamarr.server.domain.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Audio Decision Tests")
class AudioDecisionTest {

  @ParameterizedTest(name = "{0}")
  @MethodSource("announcedBitrates")
  @DisplayName("Should calculate bitrate when codec and channel count given")
  void shouldCalculateBitrateWhenCodecAndChannelCountGiven(BitrateCase bitrate) {
    assertThat(AudioDecision.bitrateFor(bitrate.codec(), bitrate.channels()))
        .isEqualTo(bitrate.expected());
  }

  // AC-3 takes the 640 kb/s that FFmpeg's encoder stops at, and E-AC-3 the 768 kb/s that streamed
  // 5.1 E-AC-3 commonly uses. A 5.0 encode announces its codec's 5.1 bitrate, and a 7.1 track
  // never announces less.
  static Stream<BitrateCase> announcedBitrates() {
    return Stream.of(
        BitrateCase.builder().codec("aac").channels(1).expected(96_000L).build(),
        BitrateCase.builder().codec("aac").channels(2).expected(128_000L).build(),
        BitrateCase.builder().codec("aac").channels(5).expected(384_000L).build(),
        BitrateCase.builder().codec("aac").channels(6).expected(384_000L).build(),
        BitrateCase.builder().codec("aac").channels(7).expected(512_000L).build(),
        BitrateCase.builder().codec("aac").channels(8).expected(512_000L).build(),
        BitrateCase.builder().codec("aac").channels(10).expected(512_000L).build(),
        BitrateCase.builder().codec("ac3").channels(6).expected(640_000L).build(),
        BitrateCase.builder().codec("eac3").channels(6).expected(768_000L).build(),
        BitrateCase.builder().codec("eac3").channels(8).expected(768_000L).build(),
        BitrateCase.builder().codec("opus").channels(1).expected(96_000L).build(),
        BitrateCase.builder().codec("opus").channels(2).expected(160_000L).build(),
        BitrateCase.builder().codec("opus").channels(3).expected(448_000L).build(),
        BitrateCase.builder().codec("opus").channels(4).expected(448_000L).build(),
        BitrateCase.builder().codec("opus").channels(5).expected(448_000L).build(),
        BitrateCase.builder().codec("opus").channels(6).expected(448_000L).build(),
        BitrateCase.builder().codec("opus").channels(7).expected(576_000L).build(),
        BitrateCase.builder().codec("opus").channels(8).expected(640_000L).build());
  }

  @Builder
  record BitrateCase(String codec, int channels, long expected) {}

  @Test
  @DisplayName("Should reject a bitrate lookup when the codec is missing")
  void shouldRejectABitrateLookupWhenTheCodecIsMissing() {
    assertThatNullPointerException()
        .isThrownBy(() -> AudioDecision.bitrateFor(null, 6))
        .withMessageContaining("codec");
  }

  @Test
  @DisplayName("Should set stereo AAC defaults when factory method called")
  void shouldSetStereoAacDefaultsWhenFactoryMethodCalled() {
    var decision = AudioDecision.stereoAac();

    assertThat(decision.mode()).isEqualTo(AudioMode.TRANSCODE);
    assertThat(decision.codec()).isEqualTo("aac");
    assertThat(decision.channels()).isEqualTo(2);
    assertThat(decision.channelLayout()).contains(ChannelLayout.STEREO);
    assertThat(decision.bitrate()).isEqualTo(128_000L);
  }

  // ADR 0050: every audio encode names its output channel layout.
  @Test
  @DisplayName("Should refuse an encode when it names no output layout")
  void shouldRefuseAnEncodeWhenItNamesNoOutputLayout() {
    var decision =
        AudioDecision.builder()
            .mode(AudioMode.TRANSCODE)
            .codec("aac")
            .channels(2)
            .bitrate(128_000L);

    assertThatThrownBy(decision::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("layout");
  }

  @Test
  @DisplayName("Should refuse an encode when its layout holds another channel count")
  void shouldRefuseAnEncodeWhenItsLayoutHoldsAnotherChannelCount() {
    var decision =
        AudioDecision.builder()
            .mode(AudioMode.TRANSCODE)
            .codec("aac")
            .channels(6)
            .bitrate(384_000L)
            .channelLayout(Optional.of(ChannelLayout.FIVE_POINT_ZERO));

    assertThatThrownBy(decision::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("layout");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("losslessEncodes")
  @DisplayName("Should refuse a FLAC or ALAC encode when it names no written samples")
  void shouldRefuseAFlacOrAlacEncodeWhenItNamesNoWrittenSamples(
      String scenario, AudioDecision.AudioDecisionBuilder encode) {
    var decision = encode.writtenSamples(Optional.empty());

    assertThatThrownBy(decision::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("samples");
  }

  static Stream<Arguments> losslessEncodes() {
    return Stream.of(
        Arguments.of("a FLAC encode", flacEncode()), Arguments.of("an ALAC encode", alacEncode()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("decisionsThatAreNotAFlacOrAlacEncode")
  @DisplayName("Should refuse written samples when the decision is not a FLAC or ALAC encode")
  void shouldRefuseWrittenSamplesWhenTheDecisionIsNotAFlacOrAlacEncode(
      String scenario, AudioDecision.AudioDecisionBuilder decision) {
    var withSamples = decision.writtenSamples(Optional.of(new WrittenSamples(48_000, 16)));

    assertThatThrownBy(withSamples::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("samples");
  }

  static Stream<Arguments> decisionsThatAreNotAFlacOrAlacEncode() {
    return Stream.of(
        Arguments.of("an AAC encode", AudioDecision.stereoAac().toBuilder()),
        Arguments.of(
            "an Opus encode",
            AudioDecision.builder()
                .mode(AudioMode.TRANSCODE)
                .codec("opus")
                .channels(2)
                .bitrate(160_000L)
                .channelLayout(Optional.of(ChannelLayout.STEREO))),
        Arguments.of(
            "an ALAC copy",
            AudioDecision.builder()
                .mode(AudioMode.COPY)
                .codec("alac")
                .channels(2)
                .bitrate(1_000_000L)
                .sourceCodecString(Optional.of("alac"))),
        Arguments.of(
            "a FLAC copy",
            AudioDecision.builder()
                .mode(AudioMode.COPY)
                .codec("flac")
                .channels(2)
                .bitrate(900_000L)
                .sourceCodecString(Optional.of("fLaC"))));
  }

  // 48 kHz × 24 bits × 6 channels.
  // FFmpeg's largest 5.1 frame of 2,400 24-bit samples: 16 + 6 × 4 + 345,600 / 8 + 2 bytes.
  @Test
  @DisplayName("Should give a FLAC encode's largest frame when the decision encodes FLAC")
  void shouldGiveAFlacEncodesLargestFrameWhenTheDecisionEncodesFlac() {
    assertThat(flacEncode().build().largestLosslessFrameBytes()).hasValue(43_242L);
  }

  // ALAC's 5.1 frame of 4,096 24-bit samples in four elements: ⌈(4 × 23 + 24 × 6 × 4,096 + 3) ÷ 8⌉
  // bytes (#503).
  @Test
  @DisplayName("Should give an ALAC encode's largest frame when the decision encodes ALAC")
  void shouldGiveAnAlacEncodesLargestFrameWhenTheDecisionEncodesAlac() {
    assertThat(alacEncode().build().largestLosslessFrameBytes()).hasValue(73_740L);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("decisionsThatAreNotALosslessEncode")
  @DisplayName(
      "Should give no largest lossless frame when the decision is not a FLAC or ALAC encode")
  void shouldGiveNoLargestLosslessFrameWhenTheDecisionIsNotAFlacOrAlacEncode(
      String scenario, AudioDecision decision) {
    assertThat(decision.largestLosslessFrameBytes()).isEmpty();
  }

  static Stream<Arguments> decisionsThatAreNotALosslessEncode() {
    return Stream.of(
        Arguments.of("an AAC encode", AudioDecision.stereoAac()),
        Arguments.of(
            "a FLAC copy",
            AudioDecision.builder()
                .mode(AudioMode.COPY)
                .codec("flac")
                .channels(2)
                .bitrate(900_000L)
                .sourceCodecString(Optional.of("fLaC"))
                .build()));
  }

  private static AudioDecision.AudioDecisionBuilder flacEncode() {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec("flac")
        .channels(6)
        .bitrate(4_492_800L)
        .channelLayout(Optional.of(ChannelLayout.FIVE_POINT_ONE_SIDE))
        .writtenSamples(Optional.of(new WrittenSamples(48_000, 24)));
  }

  private static AudioDecision.AudioDecisionBuilder alacEncode() {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec("alac")
        .channels(6)
        .bitrate(4_492_800L)
        .channelLayout(Optional.of(ChannelLayout.FIVE_POINT_ONE))
        .writtenSamples(Optional.of(new WrittenSamples(48_000, 24)));
  }

  // A copy keeps the source's own layout, which the copy job does not name.
  @Test
  @DisplayName("Should refuse an output layout when the decision copies the audio")
  void shouldRefuseAnOutputLayoutWhenTheDecisionCopiesTheAudio() {
    var decision =
        AudioDecision.builder()
            .mode(AudioMode.COPY)
            .codec("aac")
            .channels(2)
            .bitrate(128_000L)
            .sourceCodecString(Optional.of("mp4a.40.2"))
            .channelLayout(Optional.of(ChannelLayout.STEREO));

    assertThatThrownBy(decision::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("layout");
  }

  @Test
  @DisplayName("Should return the codec's HLS codec string when HLS delivery carries the codec")
  void shouldReturnCodecsHlsCodecStringWhenHlsDeliveryCarriesTheCodec() {
    assertThat(
            AudioDecision.builder()
                .mode(AudioMode.COPY)
                .codec("eac3")
                .channels(6)
                .bitrate(640_000L)
                .sourceCodecString(Optional.of("ec-3"))
                .build()
                .hlsCodecString())
        .isEqualTo("ec-3");
  }

  @Test
  @DisplayName("Should return empty HLS codec string when audio mode is none")
  void shouldReturnEmptyHlsCodecStringWhenAudioModeIsNone() {
    assertThat(AudioDecision.none().hlsCodecString()).isEmpty();
  }

  @Test
  @DisplayName("Should refuse an audio copy when the source codec string is absent")
  void shouldRefuseAnAudioCopyWhenTheSourceCodecStringIsAbsent() {
    var decision =
        AudioDecision.builder().mode(AudioMode.COPY).codec("aac").channels(2).bitrate(128_000L);

    assertThatThrownBy(decision::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("codec string");
  }

  @Test
  @DisplayName("Should preserve source values when copy decision created")
  void shouldPreserveSourceValuesWhenCopyDecisionCreated() {
    var decision =
        AudioDecision.builder()
            .mode(AudioMode.COPY)
            .codec("ac3")
            .channels(6)
            .bitrate(384_000L)
            .sourceCodecString(Optional.of("ac-3"))
            .build();

    assertThat(decision.mode()).isEqualTo(AudioMode.COPY);
    assertThat(decision.codec()).isEqualTo("ac3");
    assertThat(decision.channels()).isEqualTo(6);
    assertThat(decision.bitrate()).isEqualTo(384_000L);
  }

  @Test
  @DisplayName("Should refuse an HLS codec string when HLS delivery cannot carry the codec")
  void shouldRefuseHlsCodecStringWhenHlsDeliveryCannotCarryTheCodec() {
    var decision =
        AudioDecision.builder()
            .mode(AudioMode.TRANSCODE)
            .codec("dts")
            .channels(6)
            .bitrate(768_000L)
            .channelLayout(Optional.of(ChannelLayout.FIVE_POINT_ONE))
            .build();

    assertThatThrownBy(decision::hlsCodecString)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("dts");
  }

  @Test
  @DisplayName("Should set null codec and zero values when none decision created")
  void shouldSetNullCodecAndZeroValuesWhenNoneDecisionCreated() {
    var decision = AudioDecision.none();

    assertThat(decision.mode()).isEqualTo(AudioMode.NONE);
    assertThat(decision.codec()).isNull();
    assertThat(decision.channels()).isZero();
    assertThat(decision.bitrate()).isZero();
  }
}
