package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.LowerVariantEncode;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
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
    // Why the encode that it continues in software had replaced a copy, if it had (ADR 0104).
    @NonNull Optional<UploadBudgetCause> uploadBudgetCause,
    // The encode that failed in a lower variant beside its copy, now listed alone (ADR 0086).
    @NonNull Optional<LowerVariantEncode> failedLowerVariant,
    @NonNull PlayingChoice playsWhenCopying,
    @NonNull PlayingChoice playsWhenEncoding,
    @NonNull BudgetUse budgetUse) {

  @SuppressWarnings({"java:S1068", "java:S9438"})
  static class PlannedStreamSessionBuilder {
    private Optional<UploadBudgetCause> uploadBudgetCause = Optional.empty();
    private Optional<LowerVariantEncode> failedLowerVariant = Optional.empty();
  }

  /** Whether the stream session counts against the playback session's format-attempt budget. */
  enum BudgetUse {
    SPENDS_A_FORMAT_ATTEMPT,
    SPENDS_NO_FORMAT_ATTEMPT
  }

  boolean spendsAFormatAttempt() {
    return budgetUse == BudgetUse.SPENDS_A_FORMAT_ATTEMPT;
  }
}
