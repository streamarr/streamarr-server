package com.streamarr.server.domain.streaming;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * What stays true of one start of a stream session until it ends, so a decision that reads only
 * these facts gives the same answer whenever it runs.
 */
@Builder
public record StreamSessionFacts(
    @NonNull StreamSessionRegistration registration,
    @NonNull MediaProbe mediaProbe,
    @NonNull Optional<Duration> fixedMediaEnd,
    @NonNull Delivery delivery) {

  /** How the stream session sends the media. */
  public sealed interface Delivery {}

  /** It sends the source file itself (ADR 0045), so it holds no transcode decision. */
  public record DirectPlay() implements Delivery {}

  /** It sends what {@code transcodeDecision} says, and an encode in each of the variants. */
  public record Hls(
      @NonNull TranscodeDecision transcodeDecision, @NonNull List<QualityVariant> variants)
      implements Delivery {

    public Hls {
      variants = List.copyOf(variants);
    }
  }

  public UUID streamSessionId() {
    return registration.streamSessionId();
  }

  /**
   * Where the media the stream session delivers ends (ADR 0094). An HLS session's fixed media end,
   * such as the end of the segment holding its copied audio's last sample (ADR 0064), replaces the
   * probe's.
   */
  public Duration mediaEnd() {
    return switch (delivery) {
      case Hls _ -> fixedMediaEnd.orElseGet(mediaProbe::mediaEnd);
      case DirectPlay() -> mediaProbe.directPlayMediaEnd();
    };
  }
}
