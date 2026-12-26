package com.streamarr.server.domain.streaming;

import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What the server says about a job attempt to its worker (ADR 0137). A larger {@code revision}
 * replaces an earlier description as a whole. {@code requestedVariantRuns} is true only for a left
 * variant, and an unknown viewer has no position.
 */
@Builder(toBuilder = true)
public record JobAttemptDescription(
    long revision,
    @NonNull JobAttemptPurpose purpose,
    boolean seekWaits,
    boolean requestedVariantRuns,
    @NonNull Optional<ViewerPosition> viewerPosition) {}
