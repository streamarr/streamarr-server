package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoQuality;
import java.util.Optional;
import lombok.NonNull;

/**
 * The playback choice that a playback session plays now, and why its output differs from the output
 * that the requested playback choice asked for (ADR 0052).
 */
record PlayingChoice(
    @NonNull VideoQuality playbackChoice,
    @NonNull Optional<PlaybackFormatChange> formatChange,
    @NonNull Optional<UploadBudgetCause> formatChangeCause) {

  private static final Optional<PlaybackFormatChange> HDR_NOT_KEPT =
      Optional.of(PlaybackFormatChange.HDR_NOT_KEPT);

  PlayingChoice {
    if (formatChangeCause.isPresent() && !formatChange.equals(HDR_NOT_KEPT)) {
      throw new IllegalArgumentException(
          "The upload budget causes no format change but HDR_NOT_KEPT");
    }
  }

  /** A playback choice with a format change that the upload budget did not cause. */
  PlayingChoice(VideoQuality playbackChoice, Optional<PlaybackFormatChange> formatChange) {
    this(playbackChoice, formatChange, Optional.empty());
  }

  /** The requested playback choice, before any format change. */
  static PlayingChoice requested(@NonNull VideoQuality playbackChoice) {
    return new PlayingChoice(playbackChoice, Optional.empty());
  }

  /** The same playback choice before any format change, when it names {@code HDR_NOT_KEPT}. */
  PlayingChoice withoutHdrNotKept() {
    return formatChange.equals(HDR_NOT_KEPT) ? requested(playbackChoice) : this;
  }
}
