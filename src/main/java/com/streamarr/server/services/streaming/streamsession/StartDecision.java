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
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;

/** Whether a stream session may start now: with a plan, not at all, or once a worker has room. */
sealed interface StartDecision {

  /** What the stream session starts with. */
  sealed interface Plan extends StartDecision {}

  /**
   * Plays the source file from its container (ADR 0045). {@link StartDecider#refuseDirectPlay} can
   * still refuse the stream session that the caller builds from it.
   */
  record DirectPlay(
      @NonNull MediaProbe source,
      @NonNull SourceContainer container,
      @NonNull OptionalInt audioTrackPosition)
      implements Plan {}

  /**
   * Plays over HLS. {@code source} has the audio track that the stream session plays by default. A
   * copy's variants are the encoded lower variants beside it (ADR 0050).
   */
  @Builder
  record Hls(
      @NonNull MediaProbe source,
      @NonNull TranscodeDecision transcodeDecision,
      @NonNull List<QualityVariant> variants,
      @NonNull Map<String, VariantEncoder> variantEncoders,
      @NonNull Optional<Duration> fixedMediaEnd)
      implements Plan {

    public Hls {
      variants = List.copyOf(variants);
      variantEncoders = Map.copyOf(variantEncoders);
    }
  }

  /**
   * An Auto copy that lists no lower variants. Over the upload budget, {@code encodeInItsPlace}
   * plays instead, which is empty when no worker can start an encode now (ADR 0104).
   */
  record LoneAutoCopy(@NonNull Hls copy, @NonNull Supplier<Optional<Hls>> encodeInItsPlace)
      implements StartDecision {}

  record Refused(@NonNull CreateStreamSessionRejection rejection) implements StartDecision {}

  /**
   * No worker can take {@code decision} now. The caller tries once to stop a left variant of
   * another stream session for it, and then asks again once with the result, even if nothing
   * stopped.
   */
  record NeedsRoom(
      @NonNull TranscodeDecision decision, @NonNull Function<StopResult, StartDecision> askAgain)
      implements StartDecision {}

  enum StopResult {
    STOPPED,
    NOTHING_STOPPED
  }
}
