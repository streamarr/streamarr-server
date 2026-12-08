package com.streamarr.server.services.events.subtitle;

import java.util.UUID;
import lombok.NonNull;

/**
 * A media file's probe outcome was just stored. Published in the publication's transaction, so a
 * listener's writes commit or roll back with the outcome.
 */
public record ProbeOutcomeStoredEvent(@NonNull UUID mediaFileId, @NonNull String filepathUri) {}
