package com.streamarr.server.services.events.auth;

import java.util.UUID;
import lombok.NonNull;

/**
 * A write changed whether or how the Account manages the Profile; published inside the writer's
 * transaction. An Account that lost its grant may still manage its own Profile, so a listener reads
 * the Profile's managers again.
 */
public record ProfileManagerChangedEvent(@NonNull UUID profileId, @NonNull UUID accountId) {}
