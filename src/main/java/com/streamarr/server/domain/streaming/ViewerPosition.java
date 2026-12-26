package com.streamarr.server.domain.streaming;

import java.time.Duration;
import lombok.NonNull;

/**
 * The end of the media that a viewer has requested or reached, from the start of the media, and
 * whether playback moves it forward (ADR 0137).
 */
public record ViewerPosition(@NonNull Duration mediaTime, boolean advances) {

  /** Where the viewer is after the time has passed. */
  public ViewerPosition after(@NonNull Duration elapsed) {
    return advances ? new ViewerPosition(mediaTime.plus(elapsed), true) : this;
  }
}
