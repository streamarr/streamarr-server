package com.streamarr.server.domain.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Burned-In Subtitle Tests")
class BurnedInSubtitleTest {

  @ParameterizedTest
  @CsvSource({"hdmv_pgs_subtitle, PGS", "dvd_subtitle, VOBSUB", "dvb_subtitle, DVB"})
  @DisplayName("Should name the track's stream and format when the track holds pictures")
  void shouldNameTheTracksStreamAndFormatWhenTheTrackHoldsPictures(
      String codec, ImageSubtitleFormat format) {
    var track = track().index(5).codec(Optional.of(codec)).build();

    assertThat(BurnedInSubtitle.of(track)).contains(new BurnedInSubtitle(5, format));
  }

  @ParameterizedTest
  @ValueSource(strings = {"subrip", "ass", "ssa", "webvtt", "mov_text", "dvb_teletext"})
  @DisplayName("Should burn in nothing when the track holds text")
  void shouldBurnInNothingWhenTheTrackHoldsText(String codec) {
    var track = track().codec(Optional.of(codec)).build();

    assertThat(BurnedInSubtitle.of(track)).isEmpty();
  }

  @Test
  @DisplayName("Should burn in nothing when the probe names no codec for the track")
  void shouldBurnInNothingWhenTheProbeNamesNoCodecForTheTrack() {
    var track = track().build();

    assertThat(BurnedInSubtitle.of(track)).isEmpty();
  }

  private static StreamInfo.StreamInfoBuilder track() {
    return StreamInfo.builder().index(2).codecType("subtitle");
  }
}
