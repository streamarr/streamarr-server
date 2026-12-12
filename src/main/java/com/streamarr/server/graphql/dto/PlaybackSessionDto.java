package com.streamarr.server.graphql.dto;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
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
    OptionalInt chosenAudioTrackPosition,
    PlaybackFormatAttemptDto currentFormatAttempt,
    List<PlaybackDecisionDto> decisions,
    TrackSwitchFailureDto trackSwitchFailure) {

  public Optional<AudioSelection> audioSelection() {
    if (!(currentFormatAttempt
        instanceof PlaybackFormatAttemptDto.ReadyPlaybackFormatAttempt(var stream))) {
      return Optional.empty();
    }

    var session = stream.session();
    var chosen = chosenAudioTrackPosition.isPresent();
    var position = chosen ? chosenAudioTrackPosition : session.defaultAudioTrackPosition();
    if (position.isEmpty()) {
      return Optional.empty();
    }

    var track = position.getAsInt();
    return Optional.of(
        new AudioSelection(track, chosen, session.audioRenditionNameAt(track).orElse(null)));
  }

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
