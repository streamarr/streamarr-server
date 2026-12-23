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
    @NonNull StreamDelivery delivery,
    MediaProbe mediaProbe,
    TranscodeDecision transcodeDecision,
    @NonNull Optional<Duration> fixedMediaEnd,
    @NonNull List<QualityVariant> variants) {

  public StreamSessionFacts {
    variants = List.copyOf(variants);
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
      case HLS -> fixedMediaEnd.orElseGet(mediaProbe::mediaEnd);
      case DIRECT_PLAY -> mediaProbe.directPlayMediaEnd();
    };
  }
}
