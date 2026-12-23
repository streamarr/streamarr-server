package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/** The job attempt of a left variant, and the variant that its player requested instead. */
@Builder
public record LeftVariantStop(
    @NonNull StreamSessionRegistration registration,
    @NonNull String leftLabel,
    @NonNull UUID attemptId,
    @NonNull String requestedLabel) {}
