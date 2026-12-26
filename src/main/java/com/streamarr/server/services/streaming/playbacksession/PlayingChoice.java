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

  /** What a playback session plays that started again on {@code choice} (ADR 0119). */
  static PlayingChoice startedAgainOn(@NonNull SignedChoice choice) {
    var playbackChoice =
        choice.formatChange().filter(PlayingChoice::playsInAuto).isPresent()
            ? VideoQuality.AUTO
            : choice.requestedChoice();
    return new PlayingChoice(playbackChoice, choice.formatChange(), choice.formatChangeCause());
  }

  // Original plays on without Dolby Vision. Every other format change plays Auto, also when a later
  // stream session copies the video again (ADR 0052).
  private static boolean playsInAuto(PlaybackFormatChange change) {
    return switch (change) {
      case DOLBY_VISION_STRIPPED -> false;
      case COPY_FAILED,
          DIRECT_PLAY_FAILED,
          STARTED_WITH_ENCODE,
          AUDIO_TRACK_SWITCHED,
          SUBTITLE_TRACK_SWITCHED,
          HDR_NOT_KEPT ->
          true;
    };
  }

  /** The same playback choice before any format change, when it names {@code HDR_NOT_KEPT}. */
  PlayingChoice withoutHdrNotKept() {
    return formatChange.equals(HDR_NOT_KEPT) ? requested(playbackChoice) : this;
  }
}
