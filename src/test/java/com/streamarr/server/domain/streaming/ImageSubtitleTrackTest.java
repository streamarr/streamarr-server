package com.streamarr.server.domain.streaming;

import static com.streamarr.server.domain.streaming.ImageSubtitleFormat.DVB;
import static com.streamarr.server.domain.streaming.ImageSubtitleFormat.PGS;
import static com.streamarr.server.domain.streaming.ImageSubtitleFormat.VOBSUB;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.fixtures.StreamSessionFixture;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Image Subtitle Track Tests")
class ImageSubtitleTrackTest {

  @Test
  @DisplayName(
      "Should list each image track at its position among every subtitle track when the file mixes"
          + " text and image tracks")
  void shouldListEachImageTrackAtItsPositionAmongEverySubtitleTrackWhenTheFileMixesFormats() {
    var probe =
        probe(
            subtitle("subrip").index(2).build(),
            subtitle("hdmv_pgs_subtitle").index(3).build(),
            subtitle("ass").index(4).build(),
            subtitle("dvd_subtitle").index(5).build(),
            subtitle("dvb_subtitle").index(6).build());

    assertThat(ImageSubtitleTrack.allOf(probe))
        .extracting(ImageSubtitleTrack::position, ImageSubtitleTrack::format)
        .containsExactly(tuple(1, PGS), tuple(3, VOBSUB), tuple(4, DVB));
  }

  // A viewer selects a listed track by its position, so the position must find that track.
  @Test
  @DisplayName(
      "Should give each listed track the position that the probe finds it at when the probe lists"
          + " its streams out of stream order")
  void shouldGiveEachListedTrackThePositionThatTheProbeFindsItAtWhenStreamsAreOutOfOrder() {
    var probe =
        probe(
            subtitle("dvd_subtitle").language(Optional.of("fra")).index(5).build(),
            audioStreamBuilder("aac").index(1).build(),
            subtitle("dvb_subtitle").index(6).build(),
            subtitle("hdmv_pgs_subtitle").language(Optional.of("eng")).index(4).build(),
            subtitle("subrip").index(2).build());

    var tracks = ImageSubtitleTrack.allOf(probe);

    assertThat(tracks)
        .extracting(ImageSubtitleTrack::position, ImageSubtitleTrack::language)
        .containsExactly(
            tuple(1, Optional.of("eng")), tuple(2, Optional.of("fra")), tuple(3, Optional.empty()));
    assertThat(tracks)
        .allSatisfy(
            track ->
                assertThat(probe.subtitleTrackAt(track.position()).flatMap(BurnedInSubtitle::of))
                    .map(BurnedInSubtitle::format)
                    .contains(track.format()));
  }

  @Test
  @DisplayName(
      "Should name each image track by its language and flags, and number a repeated name, when"
          + " tracks share a language")
  void shouldNameEachImageTrackByItsLanguageAndFlagsWhenTracksShareALanguage() {
    var probe =
        probe(
            subtitle("hdmv_pgs_subtitle").language(Optional.of("eng")).index(2).build(),
            subtitle("hdmv_pgs_subtitle")
                .language(Optional.of("eng"))
                .forcedDisposition(true)
                .index(3)
                .build(),
            subtitle("hdmv_pgs_subtitle").language(Optional.of("eng")).index(4).build(),
            subtitle("dvd_subtitle").index(5).build());

    assertThat(ImageSubtitleTrack.allOf(probe))
        .extracting(ImageSubtitleTrack::name, ImageSubtitleTrack::forced)
        .containsExactly(
            tuple("English · PGS", false),
            tuple("English Forced · PGS", true),
            tuple("English · PGS 2", false),
            tuple("Unknown · VobSub", false));
  }

  // A text track is a rendition, which the HLS subtitle group names. The image tracks are named
  // among themselves, so a text track never takes a name or a number from them.
  @Test
  @DisplayName(
      "Should name an image track without a number when only a text track shares its language")
  void shouldNameAnImageTrackWithoutANumberWhenOnlyATextTrackSharesItsLanguage() {
    var probe =
        probe(
            subtitle("subrip").language(Optional.of("eng")).index(2).build(),
            subtitle("hdmv_pgs_subtitle").language(Optional.of("eng")).index(3).build());

    assertThat(ImageSubtitleTrack.allOf(probe))
        .extracting(ImageSubtitleTrack::name)
        .containsExactly("English · PGS");
  }

  // A player's menu appends " SDH" to an SDH rendition's name itself (ADR 0114). A client's own
  // list of image tracks does the same from the flag.
  @Test
  @DisplayName(
      "Should mark an SDH track as hearing impaired and leave the SDH token out of its name when"
          + " the file's disposition or the track's title says so")
  void shouldMarkAnSdhTrackAsHearingImpairedAndLeaveTheSdhTokenOutOfItsName() {
    var probe =
        probe(
            subtitle("hdmv_pgs_subtitle")
                .language(Optional.of("eng"))
                .hearingImpaired(Optional.of(true))
                .index(2)
                .build(),
            subtitle("hdmv_pgs_subtitle")
                .language(Optional.of("fra"))
                .title(Optional.of("Sous-titres SDH"))
                .index(3)
                .build(),
            subtitle("hdmv_pgs_subtitle").language(Optional.of("deu")).index(4).build());

    assertThat(ImageSubtitleTrack.allOf(probe))
        .extracting(ImageSubtitleTrack::name, ImageSubtitleTrack::hearingImpaired)
        .containsExactly(
            tuple("English · PGS", true),
            tuple("Sous-titres · PGS", true),
            tuple("German · PGS", false));
  }

  @Test
  @DisplayName("Should list no track when the file holds only text subtitle tracks")
  void shouldListNoTrackWhenTheFileHoldsOnlyTextSubtitleTracks() {
    var probe = probe(subtitle("subrip").index(2).build(), subtitle("mov_text").index(3).build());

    assertThat(ImageSubtitleTrack.allOf(probe)).isEmpty();
  }

  private static MediaProbe probe(StreamInfo... streams) {
    return StreamSessionFixture.defaultProbeBuilder().streams(List.of(streams)).build();
  }

  private static StreamInfo.StreamInfoBuilder subtitle(String codec) {
    return StreamInfo.builder().codecType("subtitle").codec(Optional.of(codec));
  }

  @Test
  @DisplayName("Should refuse to list the image tracks when it is given no probe")
  void shouldRefuseToListTheImageTracksWhenItIsGivenNoProbe() {
    assertThatNullPointerException()
        .isThrownBy(() -> ImageSubtitleTrack.allOf(null))
        .withMessage("probe is marked non-null but is null");
  }
}
