package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.EncodeFormat;
import lombok.NonNull;

/** Why a playback session's current format attempt failed, and which output it played. */
record FailedFormatAttempt(@NonNull PlaybackSessionFailure reason, @NonNull Output output) {

  /** The output that the failed format attempt played. */
  sealed interface Output {}

  /** The output that one stream session plays. */
  sealed interface StreamSessionOutput extends Output {}

  /** The format attempt sent the source file itself (ADR 0045). */
  record DirectPlay() implements StreamSessionOutput {}

  /**
   * The format attempt copied the video without Dolby Vision that the copy with Dolby Vision
   * stripped could drop.
   */
  record Copy() implements StreamSessionOutput {}

  /**
   * The format attempt copied the video and kept its Dolby Vision on a PQ or HLG base, which the
   * copy with Dolby Vision stripped plays (ADR 0052).
   */
  record DolbyVisionCopyOnAnHdrBase() implements StreamSessionOutput {}

  /** The format attempt encoded the video in this codec family and format. */
  record Encode(@NonNull String codecFamily, @NonNull EncodeFormat format)
      implements StreamSessionOutput {}

  /**
   * The format attempt played {@code encode} until its hardware encoder failed, and a format
   * attempt that continued that encode in software was refused or failed to start (ADR 0100).
   */
  record EncodeWithoutSoftwareContinuation(@NonNull Encode encode) implements Output {}
}
