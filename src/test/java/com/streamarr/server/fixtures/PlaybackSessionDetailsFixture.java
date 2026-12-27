package com.streamarr.server.fixtures;

import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionDetails;
import com.streamarr.server.services.streaming.playbacksession.StreamSessionDetails;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import lombok.experimental.UtilityClass;

@UtilityClass
public class PlaybackSessionDetailsFixture {

  /** A playback session whose first format attempt is pending, with Auto as its only choice. */
  public static PlaybackSessionDetails.PlaybackSessionDetailsBuilder
      playbackSessionDetailsBuilder() {
    return PlaybackSessionDetails.builder()
        .id(UUID.randomUUID())
        .formatAttemptCount(1)
        .maximumFormatAttempts(3)
        .requestedChoice(VideoQuality.AUTO)
        .playbackChoice(VideoQuality.AUTO)
        .formatChange(Optional.empty())
        .formatChangeCause(Optional.empty())
        .offeredChoices(List.of(VideoQuality.AUTO))
        .imageSubtitleTracks(List.of())
        .currentFormatAttempt(new PlaybackSessionDetails.FormatAttempt.Pending(UUID.randomUUID()))
        .decisions(List.of())
        .trackSwitchFailure(Optional.empty());
  }

  /** The Profile's HLS remux of a 90-minute media file, with no subtitle tracks or audio choice. */
  public static StreamSessionDetails.StreamSessionDetailsBuilder hlsStreamSessionDetailsBuilder(
      UUID ownerProfileId) {
    return StreamSessionDetails.builder()
        .id(UUID.randomUUID())
        .ownerProfileId(ownerProfileId)
        .mediaEnd(Duration.ofMinutes(90))
        .signedDecisions("signed-decisions-of-the-details")
        .videoRange(VideoRange.SDR)
        .uploadBudgetUse(UploadBudgetUse.BUDGET_OFF)
        .startPosition(Optional.empty())
        .subtitleTracks(List.of())
        .pgsDocuments(List.of())
        .fonts(List.of())
        .audioSelection(Optional.empty())
        .delivery(
            StreamSessionDetails.Hls.builder()
                .transcodeMode(TranscodeMode.REMUX)
                .replacementAudioTracks(List.of())
                .normalEnd(Optional.empty())
                .startingSubtitleRendition(Optional.empty())
                .burnedInSubtitleTrackPosition(OptionalInt.empty())
                .build());
  }
}
