package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import lombok.Builder;
import lombok.NonNull;

/** The job attempt of a left variant, and whether the start that lacks room still needs it. */
@Builder
public record LeftVariantStop(
    @NonNull StreamSessionRegistration registration,
    @NonNull String leftLabel,
    @NonNull UUID attemptId,
    @NonNull BooleanSupplier roomStillNeeded) {}
