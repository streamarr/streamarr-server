package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import java.util.Optional;
import lombok.NonNull;

/** What a target must support for this variant, independent of whether it has a free slot. */
public record VariantRequirements(
    @NonNull TranscodeDecision decision, @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {

  public static VariantRequirements initial(TranscodeDecision decision) {
    return new VariantRequirements(decision, Optional.empty());
  }

  public static VariantRequirements pinned(
      TranscodeDecision decision, @NonNull WorkerVerifiedEncoder pinnedEncoder) {
    return new VariantRequirements(decision, Optional.of(pinnedEncoder));
  }
}
