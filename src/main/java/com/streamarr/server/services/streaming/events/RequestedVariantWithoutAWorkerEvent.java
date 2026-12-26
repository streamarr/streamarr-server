package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import lombok.Builder;
import lombok.NonNull;

/**
 * No worker can go on with the variant that the player requests, and the player can go on in no
 * other variant. A copy plays again when this encode had replaced it to meet the upload budget (ADR
 * 0104).
 */
@Builder
public record RequestedVariantWithoutAWorkerEvent(
    @NonNull StreamSessionRegistration registration, @NonNull String variantLabel) {}
