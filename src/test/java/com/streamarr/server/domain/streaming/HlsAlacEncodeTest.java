package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.fixtures.ProbeFixture;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("HLS ALAC Encode Tests")
class HlsAlacEncodeTest {

  // ALAC's layouts are FFmpeg's ALAC encoder's: mono, stereo, 3.0, 4.0, 5.0, 5.1, 6.1(back) and
  // 7.1(wide). Its 7.1(wide) holds front-of-centre channels, not a second surround pair (#503).
  @ParameterizedTest(name = "{0} as {2}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          # Unchanged: ALAC carries the track's layout.
          mono           | 1 | mono
          stereo         | 2 | stereo
          3.0            | 3 | 3.0
          4.0            | 4 | 4.0
          5.0            | 5 | 5.0
          5.1            | 6 | 5.1
          6.1(back)      | 7 | 6.1(back)
          7.1(wide)      | 8 | 7.1(wide)
          # Rename: the surround pair moves from the sides to the back.
          5.0(side)      | 5 | 5.0
          5.1(side)      | 6 | 5.1
          6.1            | 7 | 6.1(back)
          7.1(wide-side) | 8 | 7.1(wide)
          # Pad: every channel stays in place, and the added ones are silent.
          3.0(back)      | 3 | 4.0
          quad           | 4 | 5.0
          2.1            | 3 | 5.1
          3.1            | 4 | 5.1
          4.1            | 5 | 6.1(back)
          6.0            | 6 | 6.1(back)
          hexagonal      | 6 | 6.1(back)
          # Downmix: no ALAC layout keeps both surround pairs.
          7.0            | 7 | 5.0
          7.1            | 8 | 5.1
          """)
  @DisplayName(
      "Should write the smallest ALAC layout that keeps every one of the track's speakers, or"
          + " ADR 0105's downmix when none does")
  void shouldWriteTheSmallestAlacLayoutThatKeepsEveryOneOfTheTracksSpeakersOrADownmixWhenNoneDoes(
      String trackLayout, int trackChannels, String alacLayout) {
    var track = new AudioTrackChannels(trackChannels, Optional.of(trackLayout));

    var encode = HlsAudioEncodes.alacEncode(alacUpTo(8), track, pcm24Bit()).orElseThrow();

    assertThat(encode.channelLayout()).map(ChannelLayout::getFfmpegName).contains(alacLayout);
  }

  @ParameterizedTest(name = "{0} channels as {1}")
  @CsvSource({"1, mono", "2, stereo", "6, 5.1", "8, 5.1"})
  @DisplayName(
      "Should write the ALAC layout for FFmpeg's default layout of the channel count when the probe"
          + " stored none")
  void shouldWriteTheAlacLayoutForFfmpegsDefaultLayoutOfTheChannelCountWhenTheProbeStoredNone(
      int trackChannels, String alacLayout) {
    var track = new AudioTrackChannels(trackChannels, Optional.empty());

    var encode = HlsAudioEncodes.alacEncode(alacUpTo(8), track, pcm24Bit()).orElseThrow();

    assertThat(encode.channelLayout()).map(ChannelLayout::getFfmpegName).contains(alacLayout);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("alacTracksUnderTheirEntrysMaximum")
  @DisplayName(
      "Should write ADR 0105's layout under the ALAC entry's channel maximum when the entry refuses"
          + " the track's ALAC layout")
  void shouldWriteAdr0105sLayoutUnderTheAlacEntrysChannelMaximumWhenTheEntryRefusesTheTracksLayout(
      AlacCap cap) {
    var encode = HlsAudioEncodes.alacEncode(alacUpTo(cap.maximum()), cap.track(), pcm24Bit());

    assertThat(encode)
        .flatMap(AudioDecision::channelLayout)
        .map(ChannelLayout::getFfmpegName)
        .contains(cap.layout());
  }

  // ADR 0105's rules for a channel maximum: a 3- or 4-channel track whose padded layout the entry
  // refuses encodes in stereo, and a larger track in 5.0 or 5.1.
  static Stream<AlacCap> alacTracksUnderTheirEntrysMaximum() {
    return Stream.of(
        AlacCap.builder().track(track("quad", 4)).maximum(4).layout("stereo").build(),
        AlacCap.builder().track(track("2.1", 3)).maximum(5).layout("stereo").build(),
        AlacCap.builder().track(track("4.1", 5)).maximum(6).layout("5.0").build(),
        AlacCap.builder().track(track("7.1(wide)", 8)).maximum(6).layout("5.1").build(),
        AlacCap.builder().track(track("6.1(back)", 7)).maximum(6).layout("5.1").build(),
        AlacCap.builder().track(track("5.1", 6)).maximum(5).layout("5.0").build(),
        AlacCap.builder().track(track("5.1", 6)).maximum(2).layout("stereo").build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("alacEncodesAndTheirCounts")
  @DisplayName(
      "Should write the track's rate at its written depth and count 65 percent of that PCM bitrate"
          + " when the server encodes ALAC")
  void
      shouldWriteTheTracksRateAtItsWrittenDepthAndCount65PercentOfThatPcmBitrateWhenTheServerEncodesAlac(
          AlacCount count) {
    assertThat(HlsAudioEncodes.alacEncode(alacUpTo(8), count.track(), count.stream()))
        .contains(count.encode());
  }

  static Stream<AlacCount> alacEncodesAndTheirCounts() {
    var surround = new AudioTrackChannels(6, Optional.of("5.1(side)"));
    return Stream.of(
        // 48,000 × 24 × 6 × 65 %
        AlacCount.builder().scenario("24-bit PCM 5.1 at 48 kHz").stream(pcm24Bit())
            .track(surround)
            .layout(ChannelLayout.FIVE_POINT_ONE)
            .samples(new WrittenSamples(48_000, 24))
            .bitrate(4_492_800L)
            .build(),
        // Decoded lossy audio writes 16 bits: 48,000 × 16 × 6 × 65 %
        AlacCount.builder().scenario("AC-3 5.1 at 48 kHz").stream(ac3At(48_000))
            .track(surround)
            .layout(ChannelLayout.FIVE_POINT_ONE)
            .samples(new WrittenSamples(48_000, 16))
            .bitrate(2_995_200L)
            .build(),
        // ALAC keeps the source's rate: 44,100 × 16 × 2 × 65 %
        AlacCount.builder().scenario("AC-3 stereo at 44.1 kHz").stream(ac3At(44_100))
            .track(new AudioTrackChannels(2, Optional.of("stereo")))
            .layout(ChannelLayout.STEREO)
            .samples(new WrittenSamples(44_100, 16))
            .bitrate(917_280L)
            .build());
  }

  @Test
  @DisplayName("Should name no ALAC encode when the probe knows no sample rate")
  void shouldNameNoAlacEncodeWhenTheProbeKnowsNoSampleRate() {
    var stream = pcm24Bit().toBuilder().sampleRate(OptionalInt.empty()).build();

    assertThat(HlsAudioEncodes.alacEncode(alacUpTo(8), stereoTrack(), stream)).isEmpty();
  }

  @Test
  @DisplayName("Should name no ALAC encode when the probe gives a sample rate of zero")
  void shouldNameNoAlacEncodeWhenTheProbeGivesASampleRateOfZero() {
    var stream = pcm24Bit().toBuilder().sampleRate(OptionalInt.of(0)).build();

    assertThat(HlsAudioEncodes.alacEncode(alacUpTo(8), stereoTrack(), stream)).isEmpty();
  }

  @Test
  @DisplayName("Should name no ALAC encode when no audio capability entry for HLS names ALAC")
  void shouldNameNoAlacEncodeWhenNoAudioCapabilityEntryForHlsNamesAlac() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.ALAC).maxChannels(8).hls(false).build()))
            .build();

    assertThat(HlsAudioEncodes.alacEncode(declaration, stereoTrack(), pcm24Bit())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should refuse to choose an ALAC encode when the declaration, the track or the stream is"
          + " missing")
  void shouldRefuseToChooseAnAlacEncodeWhenTheDeclarationTheTrackOrTheStreamIsMissing() {
    var declaration = alacUpTo(8);
    var track = stereoTrack();
    var stream = pcm24Bit();

    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.alacEncode(null, track, stream))
        .withMessageContaining("declaration");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.alacEncode(declaration, null, stream))
        .withMessageContaining("track");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.alacEncode(declaration, track, null))
        .withMessageContaining("stream");
  }

  private static ClientCapabilityDeclaration alacUpTo(int maxChannels) {
    return defaultDeclarationBuilder()
        .audio(
            List.of(
                aacEntryBuilder().build(),
                audioEntryBuilder(AudioCodec.ALAC).maxChannels(maxChannels).build()))
        .build();
  }

  private static StreamInfo pcm24Bit() {
    return ProbeFixture.audioStreamBuilder("pcm_s24le")
        .sampleRate(OptionalInt.of(48_000))
        .bitDepth(OptionalInt.of(24))
        .build();
  }

  private static StreamInfo ac3At(int sampleRate) {
    return ProbeFixture.audioStreamBuilder("ac3").sampleRate(OptionalInt.of(sampleRate)).build();
  }

  private static AudioTrackChannels track(String layout, int channels) {
    return new AudioTrackChannels(channels, Optional.of(layout));
  }

  private static AudioTrackChannels stereoTrack() {
    return new AudioTrackChannels(2, Optional.of("stereo"));
  }

  @Builder
  record AlacCount(
      @NonNull String scenario,
      @NonNull StreamInfo stream,
      @NonNull AudioTrackChannels track,
      @NonNull ChannelLayout layout,
      @NonNull WrittenSamples samples,
      long bitrate) {

    AudioDecision encode() {
      return AudioDecision.builder()
          .mode(AudioMode.TRANSCODE)
          .codec("alac")
          .channels(layout.getChannels())
          .channelLayout(Optional.of(layout))
          .writtenSamples(Optional.of(samples))
          .bitrate(bitrate)
          .build();
    }

    @Override
    public String toString() {
      return scenario;
    }
  }

  @Builder
  record AlacCap(@NonNull AudioTrackChannels track, int maximum, @NonNull String layout) {

    @Override
    public String toString() {
      return track.layout().orElse(track.count() + " channels")
          + " under an ALAC maximum of "
          + maximum;
    }
  }
}
