package com.streamarr.server.graphql.dto;

import java.util.List;
import lombok.Builder;

/**
 * {@code formatChangeCause} is null unless the upload budget caused the format change. {@code
 * audioSelection} is null while no stream session plays or it plays no audio track.
 */
@Builder
public record PlaybackSessionDto(
    String id,
    int formatAttemptCount,
    int maximumFormatAttempts,
    String requestedChoice,
    String playbackChoice,
    String formatChange,
    UploadBudgetCause formatChangeCause,
    List<String> offeredChoices,
    List<ImageSubtitleTrack> imageSubtitleTracks,
    AudioSelection audioSelection,
    PlaybackFormatAttemptDto currentFormatAttempt,
    List<PlaybackDecisionDto> decisions,
    TrackSwitchFailureDto trackSwitchFailure) {

  public record UploadBudgetCause(int internetUploadMegabitsPerSecond) {}

  /** {@code renditionName} is null when the track has no HLS rendition. */
  public record AudioSelection(int position, boolean chosenByViewer, String renditionName) {}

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
