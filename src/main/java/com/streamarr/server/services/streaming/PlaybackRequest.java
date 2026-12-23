package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.util.Set;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import lombok.Singular;

/**
 * A player's request for a stream session's media. {@code deliveries} names each delivery that
 * serves the requested resource: HLS a playlist or segment, direct play the source file, and both a
 * subtitle layer's file.
 */
@Builder
public record PlaybackRequest(
    @NonNull UUID streamSessionId,
    @NonNull AuthenticatedIdentity identity,
    @NonNull @Singular("delivery") Set<StreamDelivery> deliveries) {}
