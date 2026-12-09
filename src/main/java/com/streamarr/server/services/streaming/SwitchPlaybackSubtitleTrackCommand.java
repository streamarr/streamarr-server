package com.streamarr.server.services.streaming;

import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.time.Duration;
import java.util.OptionalInt;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * The viewer's switch to a subtitle track of the media file's stored extraction. {@code
 * subtitleTrackNumber} names the track as the extraction numbers it, and an empty one lets the
 * Profile's preferences choose. {@code position} is where the viewer watches now.
 */
@Builder
public record SwitchPlaybackSubtitleTrackCommand(
    @NonNull UUID playbackSessionId,
    @NonNull UUID streamSessionId,
    @NonNull AuthenticatedIdentity identity,
    @NonNull OptionalInt subtitleTrackNumber,
    @NonNull Duration position) {}
