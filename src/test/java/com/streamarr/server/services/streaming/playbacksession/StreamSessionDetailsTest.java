package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.domain.streaming.VideoRange;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream Session Details Tests")
class StreamSessionDetailsTest {

  private static final String SIGNED_DECISIONS = UUID.randomUUID().toString();

  private final UUID streamSessionId = UUID.randomUUID();

  @Test
  @DisplayName(
      "Should name the stream session without its signed decisions when the details render as a"
          + " string")
  void shouldNameTheStreamSessionWithoutItsSignedDecisionsWhenTheDetailsRenderAsAString() {
    var details = details().build();

    assertThat(details.toString())
        .contains(streamSessionId.toString())
        .doesNotContain(SIGNED_DECISIONS);
  }

  @Test
  @DisplayName(
      "Should leave the signed decisions out when the builder of the details renders as a string")
  void shouldLeaveTheSignedDecisionsOutWhenTheBuilderOfTheDetailsRendersAsAString() {
    assertThat(details().toString()).doesNotContain(SIGNED_DECISIONS);
  }

  private StreamSessionDetails.StreamSessionDetailsBuilder details() {
    return StreamSessionDetails.builder()
        .id(streamSessionId)
        .ownerProfileId(UUID.randomUUID())
        .mediaEnd(Duration.ofMinutes(90))
        .signedDecisions(SIGNED_DECISIONS)
        .videoRange(VideoRange.SDR)
        .uploadBudgetUse(UploadBudgetUse.BUDGET_OFF)
        .startPosition(Optional.empty())
        .subtitleTracks(List.of())
        .pgsDocuments(List.of())
        .fonts(List.of())
        .audioSelection(Optional.empty())
        .delivery(
            StreamSessionDetails.DirectPlay.builder()
                .sourceContainer(SourceContainer.MP4)
                .audioTrackPosition(OptionalInt.empty())
                .audioTracks(List.of())
                .build());
  }
}
