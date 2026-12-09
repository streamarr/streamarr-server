package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.List;
import java.util.Optional;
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
@DisplayName("HLS Opus Encode Tests")
class HlsOpusEncodeTest {

  @ParameterizedTest(name = "{0} as {2}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          mono           | 1 | mono
          stereo         | 2 | stereo
          3.0            | 3 | 3.0
          quad           | 4 | quad
          5.0            | 5 | 5.0
          5.1            | 6 | 5.1
          6.1            | 7 | 6.1
          7.1            | 8 | 7.1
          # A 3- or 4-channel layout that Opus does not carry exactly encodes in stereo.
          2.1            | 3 | stereo
          3.0(back)      | 3 | stereo
          4.0            | 4 | stereo
          3.1            | 4 | stereo
          # A side pair and a back pair are one surround pair.
          5.0(side)      | 5 | 5.0
          5.1(side)      | 6 | 5.1
          6.1(back)      | 7 | 6.1
          # 5 to 8 channels take the encoder's own layout for the count.
          4.1            | 5 | 5.0
          6.0            | 6 | 5.1
          7.1(wide)      | 8 | 7.1
          # ADR 0105: a 7.0 track gains a silent low-frequency channel.
          7.0            | 7 | 7.1
          """)
  @DisplayName(
      "Should encode the track in the Opus layout for its channels when the Opus entry accepts 8"
          + " channels")
  void shouldEncodeTheTrackInTheOpusLayoutForItsChannelsWhenTheOpusEntryAccepts8Channels(
      String trackLayout, int trackChannels, String opusLayout) {
    var encode = HlsAudioEncodes.opusEncode(opusUpTo(8), track(trackLayout, trackChannels));

    assertThat(encode.codec()).isEqualTo("opus");
    assertThat(encode.channelLayout()).map(ChannelLayout::getFfmpegName).contains(opusLayout);
  }

  @ParameterizedTest(name = "{0} at {2} bit/s")
  @CsvSource({
    "mono, 1, 96000",
    "stereo, 2, 160000",
    "3.0, 3, 448000",
    "quad, 4, 448000",
    "5.0, 5, 448000",
    "5.1, 6, 448000",
    "6.1, 7, 576000",
    "7.1, 8, 640000",
    "2.1, 3, 160000",
    "3.0(back), 3, 160000",
    "4.0, 4, 160000",
    "3.1, 4, 160000",
    "5.0(side), 5, 448000",
    "5.1(side), 6, 448000",
    "6.1(back), 7, 576000",
    "4.1, 5, 448000",
    "6.0, 6, 448000",
    "7.1(wide), 8, 640000",
    "7.0, 7, 640000"
  })
  @DisplayName(
      "Should announce the rate for the channels of the Opus layout it writes when the server"
          + " encodes a track in Opus")
  void shouldAnnounceTheRateForTheChannelsOfTheOpusLayoutItWritesWhenTheServerEncodesATrackInOpus(
      String trackLayout, int trackChannels, long bitrate) {
    var encode = HlsAudioEncodes.opusEncode(opusUpTo(8), track(trackLayout, trackChannels));

    assertThat(encode.bitrate()).isEqualTo(bitrate);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("opusTracksUnderTheirEntrysMaximum")
  @DisplayName(
      "Should encode ADR 0105's layout when the Opus entry's channel maximum caps the track")
  void shouldEncodeAdr0105sLayoutWhenTheOpusEntrysChannelMaximumCapsTheTrack(OpusCap cap) {
    var encode = HlsAudioEncodes.opusEncode(opusUpTo(cap.maximum()), cap.track());

    assertThat(encode.channelLayout()).map(ChannelLayout::getFfmpegName).contains(cap.layout());
  }

  static Stream<OpusCap> opusTracksUnderTheirEntrysMaximum() {
    return Stream.of(
        OpusCap.builder().track(track("7.0", 7)).maximum(6).layout("5.0").build(),
        OpusCap.builder().track(track("7.0", 7)).maximum(7).layout("5.0").build(),
        OpusCap.builder().track(track("7.0", 7)).maximum(5).layout("5.0").build(),
        OpusCap.builder().track(track("7.0", 7)).maximum(4).layout("stereo").build(),
        OpusCap.builder().track(track("7.0", 7)).maximum(2).layout("stereo").build(),
        OpusCap.builder().track(track("7.1", 8)).maximum(7).layout("5.1").build(),
        OpusCap.builder().track(track("7.1", 8)).maximum(6).layout("5.1").build(),
        OpusCap.builder().track(track("6.1", 7)).maximum(6).layout("5.1").build(),
        OpusCap.builder().track(track("6.1", 7)).maximum(7).layout("6.1").build(),
        OpusCap.builder().track(track("5.1", 6)).maximum(5).layout("5.0").build(),
        OpusCap.builder().track(track("5.1", 6)).maximum(4).layout("stereo").build(),
        OpusCap.builder().track(track("5.1", 6)).maximum(2).layout("stereo").build(),
        OpusCap.builder().track(track("quad", 4)).maximum(4).layout("quad").build(),
        OpusCap.builder().track(track("quad", 4)).maximum(3).layout("stereo").build(),
        OpusCap.builder().track(track("3.0", 3)).maximum(3).layout("3.0").build(),
        OpusCap.builder().track(track("stereo", 2)).maximum(1).layout("mono").build(),
        OpusCap.builder().track(track("3.0", 3)).maximum(1).layout("mono").build(),
        OpusCap.builder().track(track("quad", 4)).maximum(1).layout("mono").build(),
        OpusCap.builder().track(track("2.1", 3)).maximum(1).layout("mono").build(),
        OpusCap.builder()
            .track(new AudioTrackChannels(4, Optional.empty()))
            .maximum(1)
            .layout("mono")
            .build());
  }

  @ParameterizedTest(name = "{0} channels as {1}")
  @CsvSource({"1, mono", "2, stereo", "3, stereo", "6, 5.1", "8, 7.1"})
  @DisplayName(
      "Should encode the Opus layout for the channel count when the probe stored no layout for the"
          + " track")
  void shouldEncodeTheOpusLayoutForTheChannelCountWhenTheProbeStoredNoLayoutForTheTrack(
      int trackChannels, String opusLayout) {
    var track = new AudioTrackChannels(trackChannels, Optional.empty());

    var encode = HlsAudioEncodes.opusEncode(opusUpTo(8), track);

    assertThat(encode.channelLayout()).map(ChannelLayout::getFfmpegName).contains(opusLayout);
  }

  @Test
  @DisplayName(
      "Should refuse to choose an Opus encode when the declaration or the track is missing")
  void shouldRefuseToChooseAnOpusEncodeWhenTheDeclarationOrTheTrackIsMissing() {
    var declaration = opusUpTo(8);
    var track = new AudioTrackChannels(2, Optional.of("stereo"));

    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.opusEncode(null, track))
        .withMessageContaining("declaration");
    assertThatNullPointerException()
        .isThrownBy(() -> HlsAudioEncodes.opusEncode(declaration, null))
        .withMessageContaining("track");
  }

  private static AudioTrackChannels track(String layout, int channels) {
    return new AudioTrackChannels(channels, Optional.of(layout));
  }

  private static ClientCapabilityDeclaration opusUpTo(int maxChannels) {
    return defaultDeclarationBuilder()
        .audio(
            List.of(
                aacEntryBuilder().build(),
                audioEntryBuilder(AudioCodec.OPUS).maxChannels(maxChannels).build()))
        .build();
  }

  @Builder
  record OpusCap(@NonNull AudioTrackChannels track, int maximum, @NonNull String layout) {

    @Override
    public String toString() {
      return track.layout().orElse(track.count() + " channels")
          + " under an Opus maximum of "
          + maximum;
    }
  }
}
