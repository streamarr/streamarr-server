package com.streamarr.server.domain.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

@Tag("UnitTest")
@DisplayName("Speaker Layouts")
class SpeakerLayoutsTest {

  @ParameterizedTest(name = "{0}")
  @CsvFileSource(resources = "/audio/ffmpeg-8.1-layouts.csv")
  @DisplayName("Should keep every speaker when the probe names a standard channel layout")
  void shouldKeepEverySpeakerWhenTheProbeNamesAStandardChannelLayout(
      String layout, String decomposition) {
    var speakers = decomposition.split("\\+");
    var track = new AudioTrackChannels(speakers.length, Optional.of(layout));

    assertThat(SpeakerLayouts.decodedSpeakers(track).orElseThrow())
        .extracting(Speaker::name)
        .containsExactlyInAnyOrder(speakers);
  }
}
