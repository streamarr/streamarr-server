package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import java.util.Optional;
import lombok.NonNull;

/** Why a playback session's current format attempt failed, and which output it played. */
record FailedFormatAttempt(@NonNull PlaybackSessionFailure reason, @NonNull Output output) {

  /** Why the format attempt after this one starts. */
  DecisionReason causeOfTheNext() {
    return switch (output) {
      case DirectPlay _ -> DecisionReason.DIRECT_PLAY_FAILED;
      case Copy _, DolbyVisionCopyOnAnHdrBase _ -> DecisionReason.COPY_FAILED;
      case Encode _, EncodeWithoutSoftwareContinuation _ -> DecisionReason.ENCODE_FAILED;
    };
  }

  /** Only the upload budget kept a copy from playing, so the copy can still play (ADR 0104). */
  boolean replacedACopy() {
    return switch (output) {
      case Encode encode -> encode.replacedACopy();
      case EncodeWithoutSoftwareContinuation(var encode) -> encode.replacedACopy();
      case DirectPlay _, Copy _, DolbyVisionCopyOnAnHdrBase _ -> false;
    };
  }

  /** The output that the failed format attempt played. */
  sealed interface Output {}

  /** The output that one stream session plays. */
  sealed interface StreamSessionOutput extends Output {
    static StreamSessionOutput of(@NonNull StreamSessionFacts session) {
      return switch (session.delivery()) {
        case StreamSessionFacts.DirectPlay _ -> new DirectPlay();
        case StreamSessionFacts.Hls(var decision, _) ->
            ofHls(decision, session.uploadBudgetCause());
      };
    }

    default boolean isACopy() {
      return switch (this) {
        case Copy _, DolbyVisionCopyOnAnHdrBase _ -> true;
        case DirectPlay _, Encode _ -> false;
      };
    }

    private static StreamSessionOutput ofHls(
        TranscodeDecision decision, Optional<UploadBudgetCause> uploadBudgetCause) {
      if (!decision.transcodeMode().copiesVideo()) {
        return new Encode(
            decision.videoCodecFamily(), decision.videoEncodeFormat(), uploadBudgetCause);
      }

      if (keepsDolbyVisionOnAnHdrBase(decision)) {
        return new DolbyVisionCopyOnAnHdrBase();
      }

      return new Copy();
    }

    // Profiles 5 and 10.0 have no compatible base, so their copy has no stripped copy to fall back
    // to.
    private static boolean keepsDolbyVisionOnAnHdrBase(TranscodeDecision decision) {
      return decision
          .videoDolbyVisionOutput()
          .filter(output -> output.profile().compatibleBase() != CompatibleBase.NONE)
          .isPresent();
    }
  }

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

  /**
   * The format attempt encoded the video in this codec family and format. It names the upload
   * budget when only that kept a copy from playing (ADR 0104).
   */
  record Encode(
      @NonNull String codecFamily,
      @NonNull EncodeFormat format,
      @NonNull Optional<UploadBudgetCause> uploadBudgetCause)
      implements StreamSessionOutput {
    boolean replacedACopy() {
      return uploadBudgetCause.isPresent();
    }

    static Optional<Encode> in(@NonNull Optional<StreamSessionOutput> output) {
      return output.filter(Encode.class::isInstance).map(Encode.class::cast);
    }
  }

  /**
   * The format attempt played {@code encode} until its hardware encoder failed, and a format
   * attempt that continued that encode in software was refused or failed to start (ADR 0100).
   */
  record EncodeWithoutSoftwareContinuation(@NonNull Encode encode) implements Output {}
}
