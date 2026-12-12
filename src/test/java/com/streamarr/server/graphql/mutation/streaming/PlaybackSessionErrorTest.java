package com.streamarr.server.graphql.mutation.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.graphql.mutation.streaming.PlaybackSessionError.AudioRenditionNotFoundError;
import com.streamarr.server.graphql.mutation.streaming.PlaybackSessionError.InvalidAudioTrackSelectionError;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Playback Session Error Tests")
class PlaybackSessionErrorTest {

  @Test
  @DisplayName("Should reject a missing message when reporting an invalid audio selection")
  void shouldRejectAMissingMessageWhenReportingAnInvalidAudioSelection() {
    assertThatNullPointerException()
        .isThrownBy(() -> new InvalidAudioTrackSelectionError(null, List.of()));
  }

  @Test
  @DisplayName("Should require an input path when reporting a whole input error")
  void shouldRequireAnInputPathWhenReportingAWholeInputError() {
    var message = "Choose one audio track.";
    assertThatNullPointerException()
        .isThrownBy(() -> new InvalidAudioTrackSelectionError(message, null));
    assertThat(new InvalidAudioTrackSelectionError(message, List.of()).inputPath()).isEmpty();
  }

  @Test
  @DisplayName("Should reject a missing message when reporting an unknown rendition")
  void shouldRejectAMissingMessageWhenReportingAnUnknownRendition() {
    assertThatNullPointerException()
        .isThrownBy(() -> new AudioRenditionNotFoundError(null, List.of("audioRenditionName")));
  }

  @Test
  @DisplayName("Should reject a missing input path when reporting an unknown rendition")
  void shouldRejectAMissingInputPathWhenReportingAnUnknownRendition() {
    assertThatNullPointerException()
        .isThrownBy(() -> new AudioRenditionNotFoundError("Unknown rendition.", null));
  }
}
