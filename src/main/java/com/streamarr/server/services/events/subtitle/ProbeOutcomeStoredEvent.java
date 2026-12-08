package com.streamarr.server.services.events.subtitle;

import java.util.UUID;
import lombok.NonNull;

/**
 * A media file's probe outcome was just stored. Published in the publication's transaction, so an
 * after-commit listener acts only on an outcome that committed.
 */
public record ProbeOutcomeStoredEvent(@NonNull UUID mediaFileId, @NonNull String filepathUri) {}
