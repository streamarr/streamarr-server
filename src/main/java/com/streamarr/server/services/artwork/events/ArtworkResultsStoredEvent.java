package com.streamarr.server.services.artwork.events;

import java.util.UUID;
import lombok.NonNull;

/** An attempt at a target's primary artwork stored results, which have committed. */
public record ArtworkResultsStoredEvent(@NonNull UUID targetId) {}
