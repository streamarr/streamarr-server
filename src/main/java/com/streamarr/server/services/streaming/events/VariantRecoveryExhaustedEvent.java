package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import lombok.Builder;
import lombok.NonNull;

/**
 * A segment request found the variant's recovery exhausted: its job attempts failed on every worker
 * that can run it, or failed in a way that every later job attempt repeats.
 */
@Builder
public record VariantRecoveryExhaustedEvent(
    @NonNull StreamSessionRegistration registration, @NonNull String variantLabel) {}
