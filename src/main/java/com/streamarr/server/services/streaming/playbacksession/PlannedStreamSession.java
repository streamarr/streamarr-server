package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * A stream session that a playback session reserved: the most it may do to the video, which the
 * format-failure history narrows as its command is built, and what the playback session plays once
 * it direct-plays or copies, or once it encodes.
 */
@Builder
record PlannedStreamSession(
    @NonNull StreamSessionRegistration registration,
    @NonNull VideoFormatConstraint widestVideoFormatConstraint,
    @NonNull Optional<SoftwareContinuation> softwareContinuation,
    // A lower variant beside its copy failed, so the copy is listed alone (ADR 0086).
    boolean withoutLowerVariants,
    @NonNull PlayingChoice playsWhenCopying,
    @NonNull PlayingChoice playsWhenEncoding,
    @NonNull BudgetUse budgetUse) {

  /** Whether the stream session counts against the playback session's format-attempt budget. */
  enum BudgetUse {
    SPENDS_A_FORMAT_ATTEMPT,
    SPENDS_NO_FORMAT_ATTEMPT
  }

  /**
   * Whether it continues an encode whose hardware encoder failed, which only encodes (ADR 0044).
   */
  boolean continuesInSoftware() {
    return widestVideoFormatConstraint == VideoFormatConstraint.ENCODE_ONLY;
  }

  boolean spendsAFormatAttempt() {
    return budgetUse == BudgetUse.SPENDS_A_FORMAT_ATTEMPT;
  }
}
