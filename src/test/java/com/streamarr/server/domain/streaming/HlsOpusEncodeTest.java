package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("UnitTest")
@DisplayName("HLS Opus Encode Tests")
class HlsOpusEncodeTest {

  // FFmpeg's Opus encoder writes one layout for each channel count: mono, stereo, 3.0, quad, 5.0,
  // 5.1, 6.1 and 7.1. Its rates are #503's: 96 kb/s for mono, 160 kb/s for stereo, 448 kb/s for
  // 3.0, quad, 5.0 and 5.1, 576 kb/s for 6.1 and 640 kb/s for 7.1.
  @ParameterizedTest(name = "{0} as {2}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          mono           | 1 | mono   | 96000
          stereo         | 2 | stereo | 160000
          3.0            | 3 | 3.0    | 448000
          quad           | 4 | quad   | 448000
          5.0            | 5 | 5.0    | 448000
          5.1            | 6 | 5.1    | 448000
          6.1            | 7 | 6.1    | 576000
          7.1            | 8 | 7.1    | 640000
          # A 3- or 4-channel layout that Opus does not carry exactly encodes in stereo.
          2.1            | 3 | stereo | 160000
          3.0(back)      | 3 | stereo | 160000
          4.0            | 4 | stereo | 160000
          3.1            | 4 | stereo | 160000
          # A side pair and a back pair are one surround pair.
          5.0(side)      | 5 | 5.0    | 448000
          5.1(side)      | 6 | 5.1    | 448000
          6.1(back)      | 7 | 6.1    | 576000
          # 5 to 8 channels take the encoder's own layout for the count.
          4.1            | 5 | 5.0    | 448000
          6.0            | 6 | 5.1    | 448000
          7.1(wide)      | 8 | 7.1    | 640000
          # ADR 0105: a 7.0 track gains a silent low-frequency channel.
          7.0            | 7 | 7.1    | 640000
          """)
  @DisplayName(
      "Should encode the track in the Opus layout for its channels at that layout's rate when the"
          + " Opus entry accepts 8 channels")
  void
      shouldEncodeTheTrackInTheOpusLayoutForItsChannelsAtThatLayoutsRateWhenTheOpusEntryAccepts8Channels(
          String trackLayout, int trackChannels, String opusLayout, long bitrate) {
    var track = new AudioTrackChannels(trackChannels, Optional.of(trackLayout));

    var encode = HlsAudioEncodes.opusEncode(opusUpTo(8), track);

    assertThat(encode)
        .extracting(AudioDecision::codec, AudioDecision::bitrate)
        .containsExactly("opus", bitrate);
    assertThat(encode.channelLayout()).map(ChannelLayout::getFfmpegName).contains(opusLayout);
  }

  // ADR 0105: a 7.0 track that cannot keep its seven channels encodes in 5.0, or in stereo under a
  // maximum below 5. Under a maximum of 7, an 8-channel track encodes in 5.1.
  @ParameterizedTest(name = "{0} under an Opus maximum of {2}")
  @CsvSource({
    "7.0, 7, 6, 5.0",
    "7.0, 7, 7, 5.0",
    "7.0, 7, 5, 5.0",
    "7.0, 7, 4, stereo",
    "7.0, 7, 2, stereo",
    "7.1, 8, 7, 5.1",
    "7.1, 8, 6, 5.1",
    "6.1, 7, 6, 5.1",
    "6.1, 7, 7, 6.1",
    "5.1, 6, 5, 5.0",
    "5.1, 6, 4, stereo",
    "5.1, 6, 2, stereo",
    "quad, 4, 4, quad",
    "quad, 4, 3, stereo",
    "3.0, 3, 3, 3.0",
    "stereo, 2, 1, mono"
  })
  @DisplayName(
      "Should encode ADR 0105's layout when the Opus entry's channel maximum caps the track")
  void shouldEncodeAdr0105sLayoutWhenTheOpusEntrysChannelMaximumCapsTheTrack(
      String trackLayout, int trackChannels, int opusMaximum, String opusLayout) {
    var track = new AudioTrackChannels(trackChannels, Optional.of(trackLayout));

    var encode = HlsAudioEncodes.opusEncode(opusUpTo(opusMaximum), track);

    assertThat(encode.channelLayout()).map(ChannelLayout::getFfmpegName).contains(opusLayout);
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

  private static ClientCapabilityDeclaration opusUpTo(int maxChannels) {
    return defaultDeclarationBuilder()
        .audio(
            List.of(
                aacEntryBuilder().build(),
                audioEntryBuilder(AudioCodec.OPUS).maxChannels(maxChannels).build()))
        .build();
  }
}
