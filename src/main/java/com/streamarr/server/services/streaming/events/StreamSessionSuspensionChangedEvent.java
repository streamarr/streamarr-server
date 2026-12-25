package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import lombok.NonNull;

/**
 * A stream session was suspended, or the player of a suspended one requested a segment again.
 * Listeners read its current state. The end of a stream session is no such change.
 */
public record StreamSessionSuspensionChangedEvent(
    @NonNull StreamSessionRegistration registration) {}
