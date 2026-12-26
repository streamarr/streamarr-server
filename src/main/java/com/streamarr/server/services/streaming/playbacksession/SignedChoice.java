package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoQuality;
import java.util.Optional;
import lombok.NonNull;

/**
 * What the signed decisions hold of a playback session: the requested playback choice, and the
 * format change with the upload budget that caused it (ADR 0119).
 */
public record SignedChoice(
    @NonNull VideoQuality requestedChoice,
    @NonNull Optional<PlaybackFormatChange> formatChange,
    @NonNull Optional<UploadBudgetCause> formatChangeCause) {

  static SignedChoice of(@NonNull PlaybackSessionSnapshot snapshot) {
    return new SignedChoice(
        snapshot.requestedChoice(), snapshot.formatChange(), snapshot.formatChangeCause());
  }

  /** The requested playback choice without a format change. */
  public static SignedChoice of(@NonNull VideoQuality requestedChoice) {
    return new SignedChoice(requestedChoice, Optional.empty(), Optional.empty());
  }
}
