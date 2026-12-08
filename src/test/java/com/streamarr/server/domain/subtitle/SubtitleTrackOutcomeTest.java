package com.streamarr.server.domain.subtitle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Subtitle track outcome")
class SubtitleTrackOutcomeTest {

  @Test
  @DisplayName("Should keep only the reasons that lost lines when a track reports a count of zero")
  void shouldKeepOnlyTheReasonsThatLostLinesWhenATrackReportsACountOfZero() {
    var outcome =
        SubtitleTrackOutcome.Extracted.builder()
            .cueCount(120)
            .lostLines(
                Map.of(
                    LostLineReason.NOT_UTF8, 0L,
                    LostLineReason.ASS_DRAWING, 2L,
                    LostLineReason.OTHER, 0L))
            .build();

    assertThat(outcome.lostLines()).containsExactly(Map.entry(LostLineReason.ASS_DRAWING, 2L));
  }

  @Test
  @DisplayName("Should reject a lost-line count when it is negative")
  void shouldRejectALostLineCountWhenItIsNegative() {
    var builder =
        SubtitleTrackOutcome.Extracted.builder()
            .cueCount(120)
            .lostLines(Map.of(LostLineReason.NOT_UTF8, -1L, LostLineReason.OTHER, 3L));

    assertThatThrownBy(builder::build).isInstanceOf(NegativeLostLineCountException.class);
  }
}
