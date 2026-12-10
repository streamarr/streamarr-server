package com.streamarr.server.graphql.dto;

import java.util.List;
import lombok.Builder;

@Builder
public record PlaybackSessionDto(
    String id,
    int formatAttemptCount,
    int maximumFormatAttempts,
    String requestedChoice,
    String playbackChoice,
    String formatChange,
    List<String> offeredChoices,
    List<ImageSubtitleTrack> imageSubtitleTracks,
    PlaybackFormatAttemptDto currentFormatAttempt,
    List<PlaybackDecisionDto> decisions,
    TrackSwitchFailureDto trackSwitchFailure) {

  /** {@code language} is null when the file tags the track with none. */
  @Builder
  public record ImageSubtitleTrack(
      int position,
      String name,
      String format,
      String language,
      boolean forced,
      boolean hearingImpaired) {}
}
