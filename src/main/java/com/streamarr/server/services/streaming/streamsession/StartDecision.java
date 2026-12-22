package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;

/** Whether a stream session may start now: with a plan, not at all, or once a worker has room. */
sealed interface StartDecision {

  /** What the stream session starts with. */
  sealed interface Plan extends StartDecision {}

  /** Plays the source file from its container (ADR 0045). */
  record DirectPlay(
      @NonNull MediaProbe source,
      @NonNull SourceContainer container,
      @NonNull OptionalInt audioTrackPosition)
      implements Plan {}

  /**
   * Plays over HLS. {@code source} has the audio track that the stream session plays by default. A
   * copy has no variants, and so no variant encoders.
   */
  @Builder
  record Hls(
      @NonNull MediaProbe source,
      @NonNull TranscodeDecision transcodeDecision,
      @NonNull List<QualityVariant> variants,
      @NonNull Map<String, VariantEncoder> variantEncoders,
      @NonNull Optional<Duration> fixedMediaEnd)
      implements Plan {}

  record Refused(@NonNull CreateStreamSessionRejection rejection) implements StartDecision {}

  /**
   * No worker has a free slot. The caller tries the decisions in order until it stops a left
   * variant of another stream session to make room for one, and then asks again in any case.
   */
  record NeedsRoom(
      @NonNull List<TranscodeDecision> forAnyOf, @NonNull Supplier<StartDecision> askAgain)
      implements StartDecision {

    public NeedsRoom {
      forAnyOf = List.copyOf(forAnyOf);
    }
  }
}
