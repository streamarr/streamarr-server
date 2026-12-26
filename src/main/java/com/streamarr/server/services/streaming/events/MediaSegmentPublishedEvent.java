package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/** A job attempt's upload stored the variant's media segment at {@code segmentIndex}. */
@Builder
public record MediaSegmentPublishedEvent(
    @NonNull StreamSessionRegistration registration,
    @NonNull UUID jobAttemptId,
    @NonNull String variantLabel,
    int segmentIndex) {}
