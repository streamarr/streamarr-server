package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoQuality;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playing Choice Tests")
class PlayingChoiceTest {

  // ADR 0106: the upload budget causes HDR_NOT_KEPT alone.
  @ParameterizedTest
  @MethodSource("whatTheUploadBudgetNeverCauses")
  @DisplayName(
      "Should refuse the upload budget as the cause when the format change is not HDR_NOT_KEPT")
  void shouldRefuseTheUploadBudgetAsTheCauseWhenTheFormatChangeIsNotHdrNotKept(
      Optional<PlaybackFormatChange> formatChange) {
    var cause = Optional.of(new UploadBudgetCause(40));

    assertThatIllegalArgumentException()
        .isThrownBy(() -> new PlayingChoice(VideoQuality.AUTO, formatChange, cause));
  }

  static Stream<Optional<PlaybackFormatChange>> whatTheUploadBudgetNeverCauses() {
    return Stream.concat(
        Stream.of(Optional.empty()),
        Stream.of(PlaybackFormatChange.values())
            .filter(change -> change != PlaybackFormatChange.HDR_NOT_KEPT)
            .map(Optional::of));
  }
}
