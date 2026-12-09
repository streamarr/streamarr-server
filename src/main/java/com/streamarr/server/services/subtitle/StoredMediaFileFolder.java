package com.streamarr.server.services.subtitle;

import java.time.Instant;
import java.util.UUID;
import lombok.NonNull;

/** A media file's folder that held nothing when the store listed it, with its last write. */
public record StoredMediaFileFolder(@NonNull UUID mediaFileId, @NonNull Instant lastModified) {}
