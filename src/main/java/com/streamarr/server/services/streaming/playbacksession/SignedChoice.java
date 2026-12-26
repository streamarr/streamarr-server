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

  /**
   * This choice in a playback session that started again, which offers only Original and Auto. A
   * fixed quality becomes Auto, which names no format change but {@code HDR_NOT_KEPT} (ADR 0119).
   */
  SignedChoice whenStartedAgain() {
    return switch (requestedChoice) {
      case ORIGINAL, AUTO -> this;
      case LOW_360P, MEDIUM_480P, HIGH_720P, FULL_HD_1080P, UHD_4K -> inAuto();
    };
  }

  private SignedChoice inAuto() {
    if (!formatChange.equals(Optional.of(PlaybackFormatChange.HDR_NOT_KEPT))) {
      return of(VideoQuality.AUTO);
    }

    return new SignedChoice(VideoQuality.AUTO, formatChange, formatChangeCause);
  }
}
