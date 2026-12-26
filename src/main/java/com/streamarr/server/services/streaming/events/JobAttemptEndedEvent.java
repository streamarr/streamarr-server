package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import lombok.NonNull;

/**
 * A job attempt of the stream session, whose start its worker had confirmed, ended in any way. The
 * publisher can hold a lock around all worker sessions, so a listener hands its work on.
 */
public record JobAttemptEndedEvent(@NonNull StreamSessionRegistration registration) {}
