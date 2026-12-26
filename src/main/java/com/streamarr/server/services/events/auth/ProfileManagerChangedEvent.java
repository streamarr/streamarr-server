package com.streamarr.server.services.events.auth;

import java.util.UUID;
import lombok.NonNull;

/**
 * A write made the Account one of the Profile's managers or ended that; published inside the
 * writer's transaction. Whether it manages the Profile now is what the Profile's managers say.
 */
public record ProfileManagerChangedEvent(@NonNull UUID profileId, @NonNull UUID accountId) {}
