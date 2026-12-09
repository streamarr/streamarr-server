package com.streamarr.server.services.events.subtitle;

import java.util.UUID;
import lombok.NonNull;

/**
 * A media file's subtitle extraction execution ended with a stored outcome: the extraction, or the
 * failure after the last attempt. Published after that commits, and again when an execution of a
 * stored extraction ends.
 */
public record SubtitleExtractionFinishedEvent(@NonNull UUID mediaFileId) {}
