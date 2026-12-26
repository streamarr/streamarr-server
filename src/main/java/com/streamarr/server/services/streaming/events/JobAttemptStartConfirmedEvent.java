package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/** A worker reports that it started a job attempt, on the encoder that it was dispatched for. */
@Builder
public record JobAttemptStartConfirmedEvent(
    @NonNull StreamSessionRegistration registration,
    @NonNull UUID jobAttemptId,
    @NonNull String variantLabel) {}
