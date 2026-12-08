package com.streamarr.server.domain.subtitle;

import static com.streamarr.server.fixtures.SubtitleExtractionFixture.inFileTrack;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Subtitle extraction outcome")
class SubtitleExtractionOutcomeTest {

  @Test
  @DisplayName(
      "Should list tracks by number and fonts by stream index when they arrive in another order")
  void shouldListTracksByNumberAndFontsByStreamIndexWhenTheyArriveInAnotherOrder() {
    var first = track(0, 2);
    var second = track(1, 3);
    var lowerFont = font(7);
    var higherFont = font(9);

    var extracted =
        new SubtitleExtractionOutcome.Extracted(
            List.of(second, first), List.of(higherFont, lowerFont));

    assertThat(extracted.tracks()).containsExactly(first, second);
    assertThat(extracted.fonts()).containsExactly(lowerFont, higherFont);
  }

  private static SubtitleTrackResult track(int trackNumber, int streamIndex) {
    return new SubtitleTrackResult(
        inFileTrack(trackNumber, streamIndex).build(),
        SubtitleTrackOutcome.Extracted.builder().cueCount(10).build());
  }

  private static SubtitleFont font(int streamIndex) {
    return SubtitleFont.builder()
        .streamIndex(streamIndex)
        .outcome(new SubtitleFontOutcome.Delivered(1_024))
        .build();
  }
}
