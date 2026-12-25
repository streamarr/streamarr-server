package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import lombok.NonNull;

/**
 * A stream session was suspended, or a suspended one resumed. Listeners read its current state. The
 * end of a stream session is no such change.
 */
public record StreamSessionSuspensionChangedEvent(
    @NonNull StreamSessionRegistration registration) {}
