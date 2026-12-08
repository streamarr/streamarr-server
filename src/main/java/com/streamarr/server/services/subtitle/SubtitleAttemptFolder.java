package com.streamarr.server.services.subtitle;

import java.util.UUID;
import lombok.NonNull;

/**
 * The folder of one subtitle extraction attempt's documents and fonts. An attempt writes only into
 * its own folder, and the folder becomes current when the server publishes the attempt's
 * extraction.
 */
public record SubtitleAttemptFolder(@NonNull UUID mediaFileId, @NonNull UUID attemptId) {}
