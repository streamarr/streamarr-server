package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import lombok.Builder;
import lombok.NonNull;

/**
 * The hardware encoder of the variant that the player requests failed, so the playback session
 * continues the encode on the software encoder of the same codec family (ADR 0044). After a lower
 * variant's, the copy beside it plays on alone (ADR 0086).
 */
@Builder
public record RequestedVariantHardwareEncoderFailedEvent(
    @NonNull StreamSessionRegistration registration, @NonNull String variantLabel) {}
