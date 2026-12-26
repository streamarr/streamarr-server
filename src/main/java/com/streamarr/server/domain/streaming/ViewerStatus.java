package com.streamarr.server.domain.streaming;

import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What the server tells a worker about a viewer, for one job attempt (ADR 0137). One with a larger
 * {@code revision} replaces an earlier one as a whole. {@code requestedVariantRuns} is true only
 * for a left variant, and an unknown viewer has no position.
 */
@Builder(toBuilder = true)
public record ViewerStatus(
    long revision,
    @NonNull JobAttemptPurpose purpose,
    boolean seekWaits,
    boolean requestedVariantRuns,
    @NonNull Optional<ViewerPosition> viewerPosition) {}
