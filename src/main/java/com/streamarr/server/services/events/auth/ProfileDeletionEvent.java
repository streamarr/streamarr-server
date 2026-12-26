package com.streamarr.server.services.events.auth;

import java.util.UUID;
import lombok.NonNull;

/**
 * A Profile is about to be deleted. It is published inside the writer's transaction, while the
 * Profile is locked and before what belongs to it goes with it.
 */
public record ProfileDeletionEvent(@NonNull UUID profileId) {}
