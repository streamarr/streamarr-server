package com.streamarr.server.services.events.subtitle;

import java.util.UUID;
import lombok.NonNull;

/**
 * A stream session request found a successful stored probe outcome for the media file, so a viewer
 * is about to play the file.
 */
public record PlayableMediaFileRequestedEvent(@NonNull UUID mediaFileId) {}
